// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.postgresql.engine;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A loopback TCP proxy to the test database that a proof can break on demand: it refuses new connections, accepts
 * them and never answers the start-up, swallows replies starting at BEGIN, resets the client connection at the
 * {@code COMMIT} of a transaction, either before the database sees the commit or after the database applied it, or
 * resets it at the final clock read of a permission check, before the database sees that statement.
 *
 * <p>The proxy understands only enough of the PostgreSQL frontend and backend message framing to find a simple or
 * extended query that is exactly {@code COMMIT} and its {@code CommandComplete} response. It keeps a journal of the
 * statements it forwarded, so that a proof can state which statements of a transaction reached the database and in
 * which order. Every other byte is forwarded unchanged. A client that negotiates TLS is not supported. The first
 * message after the optional start-up is expected to be a typed message.
 *
 * <p>Whenever a connection of the client ends, for any reason, the proxy ends the upstream connection as well, so the
 * database rolls back whatever the client left open. Every {@link #arm(Fault)} that changes how connections are
 * accepted ends the live connections, so that a pooled connection cannot bypass the fault.
 */
final class HandoffPgProxy implements AutoCloseable {

    /** What the proxy does to the connections it carries. */
    enum Fault {
        /** Forward everything. */
        NONE,
        /** Stop listening, so that a new connection is refused, and end the live connections. */
        REFUSE,
        /** Accept connections and never answer them, and end the live connections. */
        STALL_CONNECT,
        /** Suppress replies starting with the database acknowledgement of BEGIN. */
        STALL_READ,
        /** Reset the client connection when it sends {@code COMMIT}, before the database sees it. */
        RESET_BEFORE_COMMIT,
        /** Let the database apply {@code COMMIT}, then reset the client connection before the answer reaches it. */
        RESET_AFTER_COMMIT,
        /**
         * Reset the client connection when it sends the clock read that ends a permission check, before the database
         * sees that statement, once its transaction has locked an outbox row. No commit is ever sent.
         */
        RESET_AT_CLOCK_READ
    }

    /** The statement of the permission check that samples the database clock last, normalized. */
    private static final String CLOCK_READ = "SELECT CLOCK_TIMESTAMP() AS SAMPLED_AT";

    private static final int CONNECT_UPSTREAM_MS = 5_000;

    private final InetAddress loopback = InetAddress.getLoopbackAddress();
    private final String upstreamHost;
    private final int upstreamPort;
    private final int port;
    private final Object lock = new Object();
    private final Set<Link> links = ConcurrentHashMap.newKeySet();
    private final AtomicInteger appliedCommits = new AtomicInteger();
    private final AtomicInteger resets = new AtomicInteger();
    private final AtomicInteger stalledConnections = new AtomicInteger();
    private final AtomicInteger droppedFrames = new AtomicInteger();
    private final AtomicInteger commitRequests = new AtomicInteger();
    private final AtomicInteger commitCompletions = new AtomicInteger();
    private final AtomicInteger clockReadResets = new AtomicInteger();
    private final List<String> statements = new CopyOnWriteArrayList<>();

    private volatile Fault fault = Fault.NONE;
    private ServerSocket listener;
    private boolean closed;

    /**
     * Starts listening on a free loopback port.
     *
     * @param upstreamHost the database host
     * @param upstreamPort the database port
     * @throws IOException if no port can be bound
     */
    HandoffPgProxy(String upstreamHost, int upstreamPort) throws IOException {
        this.upstreamHost = upstreamHost;
        this.upstreamPort = upstreamPort;
        this.listener = bind(0);
        this.port = listener.getLocalPort();
        accepting(listener);
    }

    /**
     * The loopback port clients connect to; it never changes while the proxy lives.
     *
     * @return the port
     */
    int port() {
        return port;
    }

    /**
     * Makes the fault apply from now on.
     *
     * @param next the fault
     */
    void arm(Fault next) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            fault = next;
            switch (next) {
                case REFUSE -> {
                    stopListening();
                    endAll();
                }
                case STALL_CONNECT -> {
                    startListening();
                    endAll();
                }
                case NONE -> startListening();
                case STALL_READ, RESET_BEFORE_COMMIT, RESET_AFTER_COMMIT, RESET_AT_CLOCK_READ -> startListening();
            }
        }
    }

    /** Ends the fault: forwards again, listens again on the same port, and ends every connection that carried it. */
    void recover() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            fault = Fault.NONE;
            startListening();
            endAll();
        }
    }

    /**
     * The number of successful commit responses withheld from the client.
     *
     * @return the count
     */
    int appliedCommits() {
        return appliedCommits.get();
    }

    /**
     * The number of client connections the proxy reset.
     *
     * @return the count
     */
    int resets() {
        return resets.get();
    }

    /**
     * The number of connections that were accepted and never answered.
     *
     * @return the count
     */
    int stalledConnections() {
        return stalledConnections.get();
    }

    /**
     * The number of database answers that were swallowed.
     *
     * @return the count
     */
    int droppedFrames() {
        return droppedFrames.get();
    }

    /**
     * The number of {@code COMMIT} statements clients sent, whether they were forwarded or reset.
     *
     * @return the count
     */
    int commitRequests() {
        return commitRequests.get();
    }

    /**
     * The number of commit responses of the database that were forwarded to the client.
     *
     * @return the count
     */
    int commitCompletions() {
        return commitCompletions.get();
    }

    /**
     * The number of client connections reset at the clock read of a permission check.
     *
     * @return the count
     */
    int clockReadResets() {
        return clockReadResets.get();
    }

    /**
     * The position of the end of the statement journal, to read what follows it later.
     *
     * @return the number of statements journaled so far
     */
    int statementMark() {
        return statements.size();
    }

    /**
     * The statements clients sent after a mark, in the order the proxy read them. Each is the stripped text of a
     * simple query or of the parse of an extended one, so a client that caches prepared statements journals a
     * statement only the first time a connection uses it.
     *
     * @param mark a value of {@link #statementMark()}
     * @return the statements, oldest first
     */
    List<String> statementsSince(int mark) {
        return List.copyOf(statements.subList(Math.min(mark, statements.size()), statements.size()));
    }

    /**
     * The number of connections that are alive right now.
     *
     * @return the count
     */
    int liveConnections() {
        return links.size();
    }

    @Override
    public void close() {
        synchronized (lock) {
            closed = true;
            stopListening();
            endAll();
        }
    }

    // --- Listening ---

    private ServerSocket bind(int at) throws IOException {
        ServerSocket socket = new ServerSocket();
        try {
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(loopback, at), 32);
        } catch (IOException | RuntimeException failure) {
            socket.close();
            throw failure;
        }
        return socket;
    }

    private void startListening() {
        if (listener != null) {
            return;
        }
        try {
            listener = bind(port);
        } catch (IOException failure) {
            throw new IllegalStateException("The proxy cannot listen again on its port", failure);
        }
        accepting(listener);
    }

    private void stopListening() {
        ServerSocket current = listener;
        listener = null;
        if (current != null) {
            closeQuietly(current);
        }
    }

    private void accepting(ServerSocket socket) {
        Thread thread = new Thread(
                () -> {
                    while (true) {
                        Socket client;
                        try {
                            client = socket.accept();
                        } catch (IOException ended) {
                            return;
                        }
                        carry(client);
                    }
                },
                "handoff-pg-proxy-accept-" + port());
        thread.setDaemon(true);
        thread.start();
    }

    private void carry(Socket client) {
        Fault current = fault;
        if (current == Fault.REFUSE) {
            closeQuietly(client);
            return;
        }
        if (current == Fault.STALL_CONNECT) {
            stalledConnections.incrementAndGet();
            Link link = new Link(client, null);
            links.add(link);
            link.holdSilently();
            return;
        }
        Socket upstream = new Socket();
        try {
            upstream.connect(new InetSocketAddress(upstreamHost, upstreamPort), CONNECT_UPSTREAM_MS);
        } catch (IOException failure) {
            closeQuietly(upstream);
            closeQuietly(client);
            return;
        }
        Link link = new Link(client, upstream);
        links.add(link);
        link.pump();
    }

    private void endAll() {
        for (Link link : links) {
            link.end(false);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException ignored) {
            // Nothing is left to release.
        }
    }

    // --- One client connection and its upstream ---

    private final class Link {
        private final Socket client;
        private final Socket upstream;
        private volatile boolean withholdCommit;
        private boolean stallReads;
        private boolean rowLocked;

        Link(Socket client, Socket upstream) {
            this.client = client;
            this.upstream = upstream;
        }

        /** Reads and discards what the client sends, so that its start-up stays unanswered. */
        void holdSilently() {
            Thread thread = new Thread(
                    () -> {
                        try {
                            byte[] sink = new byte[1024];
                            while (client.getInputStream().read(sink) >= 0) {
                                // The start-up is never answered.
                            }
                        } catch (IOException ignored) {
                            // The client or the proxy ended the connection.
                        } finally {
                            end(false);
                        }
                    },
                    "handoff-pg-proxy-stall");
            thread.setDaemon(true);
            thread.start();
        }

        void pump() {
            thread("requests", this::requests);
            thread("answers", this::answers);
        }

        private void thread(String name, Runnable body) {
            Thread thread = new Thread(body, "handoff-pg-proxy-" + name);
            thread.setDaemon(true);
            thread.start();
        }

        /** Ends both sides; a reset leaves the client with a connection reset instead of an orderly close. */
        void end(boolean reset) {
            links.remove(this);
            if (reset) {
                try {
                    client.setSoLinger(true, 0);
                } catch (IOException ignored) {
                    // The close below still ends the connection.
                }
            }
            closeQuietly(client);
            if (upstream != null) {
                closeQuietly(upstream);
            }
        }

        private void requests() {
            try {
                DataInputStream in = new DataInputStream(client.getInputStream());
                OutputStream out = upstream.getOutputStream();
                int startup = in.readInt();
                byte[] startupBody = new byte[startup - 4];
                in.readFully(startupBody);
                out.write(ByteBuffer.allocate(startup)
                        .putInt(startup)
                        .put(startupBody)
                        .array());
                out.flush();
                while (true) {
                    int type = in.read();
                    if (type < 0) {
                        return;
                    }
                    int length = in.readInt();
                    byte[] body = new byte[length - 4];
                    in.readFully(body);
                    String statement = statementOf(type, body);
                    String normalized =
                            statement == null ? "" : statement.strip().toUpperCase(Locale.ROOT);
                    if (!normalized.isEmpty()) {
                        statements.add(statement.strip());
                        trackTransaction(normalized);
                    }
                    if (normalized.equals(CLOCK_READ) && rowLocked && fault == Fault.RESET_AT_CLOCK_READ) {
                        clockReadResets.incrementAndGet();
                        resets.incrementAndGet();
                        end(true);
                        return;
                    }
                    if (isCommit(normalized)) {
                        commitRequests.incrementAndGet();
                        Fault current = fault;
                        if (current == Fault.RESET_BEFORE_COMMIT) {
                            resets.incrementAndGet();
                            end(true);
                            return;
                        }
                        if (current == Fault.RESET_AFTER_COMMIT) {
                            withholdCommit = true;
                        }
                    }
                    out.write(frame(type, length, body));
                    out.flush();
                }
            } catch (IOException | RuntimeException ignored) {
                // Either side went away.
            } finally {
                end(false);
            }
        }

        /** Remembers whether the open transaction has locked an outbox row, which its clock read then follows. */
        private void trackTransaction(String normalized) {
            if (normalized.startsWith("BEGIN")
                    || normalized.startsWith("COMMIT")
                    || normalized.startsWith("ROLLBACK")
                    || normalized.equals("END")) {
                rowLocked = false;
            } else if (normalized.contains("FOR UPDATE") && normalized.contains("OUTBOX")) {
                rowLocked = true;
            }
        }

        private void answers() {
            try {
                DataInputStream in = new DataInputStream(upstream.getInputStream());
                OutputStream out = client.getOutputStream();
                while (true) {
                    int type = in.read();
                    if (type < 0) {
                        return;
                    }
                    int length = in.readInt();
                    byte[] body = new byte[length - 4];
                    in.readFully(body);
                    if (fault == Fault.STALL_READ
                            && type == 'C'
                            && text(body, 0).equals("BEGIN")) {
                        stallReads = true;
                    }
                    if (stallReads) {
                        droppedFrames.incrementAndGet();
                        continue;
                    }
                    if (withholdCommit) {
                        // Only a successful CommandComplete proves PostgreSQL committed. Never forward it.
                        if (type == 'C' && text(body, 0).equals("COMMIT")) {
                            appliedCommits.incrementAndGet();
                            resets.incrementAndGet();
                            end(true);
                            return;
                        }
                        if (type == 'Z') {
                            end(true);
                            return;
                        }
                        continue;
                    }
                    if (type == 'C' && text(body, 0).equals("COMMIT")) {
                        commitCompletions.incrementAndGet();
                    }
                    out.write(frame(type, length, body));
                    out.flush();
                }
            } catch (IOException | RuntimeException ignored) {
                // Either side went away.
            } finally {
                end(false);
            }
        }
    }

    private static byte[] frame(int type, int length, byte[] body) {
        return ByteBuffer.allocate(1 + length)
                .put((byte) type)
                .putInt(length)
                .put(body)
                .array();
    }

    /** The statement of a simple query or of the parse of an extended one, or {@code null} for any other message. */
    private static String statementOf(int type, byte[] body) {
        if (type == 'Q') {
            return text(body, 0);
        }
        if (type == 'P') {
            int afterName = indexOfNul(body, 0) + 1;
            return afterName <= 0 || afterName >= body.length ? "" : text(body, afterName);
        }
        return null;
    }

    /** Whether the normalized statement of a message is a commit. */
    private static boolean isCommit(String normalized) {
        return normalized.equals("COMMIT")
                || normalized.equals("COMMIT;")
                || normalized.startsWith("COMMIT ")
                || normalized.equals("END");
    }

    private static int indexOfNul(byte[] bytes, int from) {
        for (int i = from; i < bytes.length; i++) {
            if (bytes[i] == 0) {
                return i;
            }
        }
        return -1;
    }

    private static String text(byte[] bytes, int from) {
        int end = indexOfNul(bytes, from);
        return new String(bytes, from, (end < 0 ? bytes.length : end) - from, StandardCharsets.UTF_8);
    }
}
