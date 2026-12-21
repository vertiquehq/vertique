// SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
// SPDX-License-Identifier: EUPL-1.2

package dev.vertique.workflow.dsl;

import dev.vertique.workflow.exception.WorkflowDefinitionException;
import dev.vertique.workflow.ops.ServiceFailure;
import dev.vertique.workflow.plan.ReplySignals;
import dev.vertique.workflow.registry.CallbackId;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/** Record one contribution without exposing the host, then resolve forward references before emitting anything. */
final class StepRecorder<S> implements WorkflowStepContext<S> {
    private static final Pattern NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
    private final Thread owner = Thread.currentThread();

    private record Edge(String role, String target) {}

    private final Map<String, List<Edge>> edges = new LinkedHashMap<>();
    private final List<Consumer<WorkflowBuilder<S>>> operations = new ArrayList<>();
    private final Map<String, Map<String, String>> decisions = new LinkedHashMap<>();
    private boolean closed;
    private String failure;

    final String id;
    final Map<String, String> exits = new LinkedHashMap<>();
    final Set<String> nodes = new LinkedHashSet<>();
    final Set<String> calls = new LinkedHashSet<>();
    final Set<String> stateTimers = new LinkedHashSet<>();
    final Map<String, String> resolvers = new LinkedHashMap<>();

    StepRecorder(String id) {
        this.id = safeName(id);
    }

    static String safeName(String value) {
        return value != null && NAME.matcher(value).matches() ? value : "<invalid>";
    }

    void record(WorkflowStep<S> fragment) {
        try {
            if (id.equals("<invalid>")) throw invalid("invalid placement");
            fragment.contribute(this);
        } finally {
            closed = true;
        }
        if (failure != null) throw new WorkflowDefinitionException(failure);
        validateGraph();
    }

    private void checkOpen() {
        if (Thread.currentThread() != owner || closed)
            throw new IllegalStateException("Step context is closed or off thread");
        if (failure != null) throw new WorkflowDefinitionException(failure);
    }

    private WorkflowDefinitionException invalid(String reason) {
        failure = "Placement " + id + ": " + reason;
        return new WorkflowDefinitionException(failure);
    }

    String diagnostic() {
        return failure == null ? "Placement " + id + ": contribution failed" : failure;
    }

    private void name(String value, String role) {
        if (safeName(value).equals("<invalid>")) throw invalid(role + " <invalid>");
    }

    private void begin(String local) {
        checkOpen();
        name(local, "local");
        if (edges.isEmpty() && !"entry".equals(local)) throw invalid("first operation must be entry");
        if ("reply".equals(local)) throw invalid("reserved local reply");
        if (edges.containsKey(local)) throw invalid("duplicate local " + local);
        nodes.add(resolve(local));
    }

    private void require(String local, String role, Object value) {
        if (value == null) throw invalid("null " + role + " at " + local);
    }

    private Edge edge(String local, String role, String target) {
        require(local, role, target);
        return new Edge(role, target);
    }

    private void positive(String local, Duration value, String role) {
        if (value.isZero() || value.isNegative()) {
            invalid("nonpositive " + role + " at " + local);
            throw new IllegalArgumentException(role + " must be positive");
        }
    }

    private String resolve(String local) {
        if (local.startsWith("@")) return exits.get(local.substring(1));
        return local.equals("entry") ? id : id + "." + local;
    }

    @Override
    public void exit(String name, String targetStepId) {
        checkOpen();
        name(name, "exit");
        if (targetStepId == null
                || targetStepId.isBlank()
                || !StandardCharsets.UTF_8.newEncoder().canEncode(targetStepId)) {
            throw invalid("invalid target for exit " + name);
        }
        if (exits.putIfAbsent(name, targetStepId) != null) throw invalid("duplicate exit " + name);
    }

    @Override
    public <P, R> void call(
            String local,
            String targetId,
            Function<S, P> request,
            Class<R> replyType,
            BiFunction<S, R, S> applyReply,
            String success,
            BiFunction<S, ServiceFailure, S> applyFailure,
            String failureRoute,
            Duration timeout,
            Function<S, S> onTimeout,
            String expired) {
        begin(local);
        require(local, "service", targetId);
        require(local, "request", request);
        require(local, "reply type", replyType);
        require(local, "reply reducer", applyReply);
        require(local, "failure reducer", applyFailure);
        require(local, "timeout", timeout);
        require(local, "timeout mutator", onTimeout);
        if (targetId.isBlank()) throw invalid("empty service at " + local);
        positive(local, timeout, "timeout");
        String step = resolve(local);
        calls.add(step);
        nodes.add(ReplySignals.waitStepId(step));
        edges.put(
                local,
                List.of(
                        edge(local, "success", success),
                        edge(local, "failure", failureRoute),
                        edge(local, "expired", expired)));
        operations.add(builder -> builder.call(step, targetId, request::apply)
                .onReply(replyType, applyReply)
                .toStepOnReply(resolve(success))
                .onFailure(applyFailure)
                .toStepOnFailure(resolve(failureRoute))
                .timeoutAfter(timeout)
                .onTimeout(onTimeout)
                .toStepOnTimeout(resolve(expired)));
    }

    @Override
    public void decide(String local, Function<S, String> select, Map<String, String> routes) {
        begin(local);
        require(local, "selector", select);
        require(local, "routes", routes);
        var snapshot = new TreeMap<String, String>();
        try {
            for (var entry : routes.entrySet()) {
                String label = entry.getKey();
                name(label, "label");
                String target = entry.getValue();
                require(local, "route", target);
                if (snapshot.putIfAbsent(label, target) != null) throw invalid("duplicate label at " + local);
            }
        } catch (VirtualMachineError fatal) {
            throw fatal;
        } catch (Throwable ignored) {
            if (failure == null) throw invalid("route copy failed at " + local);
            throw new WorkflowDefinitionException(failure);
        }
        if (snapshot.isEmpty()) throw invalid("empty decision at " + local);
        edges.put(
                local,
                snapshot.values().stream()
                        .map(target -> new Edge("route", target))
                        .toList());
        decisions.put(local, snapshot);
        operations.add(builder -> {
            String step = resolve(local);
            Map<String, String> frozen = Map.copyOf(snapshot);
            builder.decideWithCallbackId(step, checked(step, select, frozen), new CallbackId(resolvers.get(local)));
        });
    }

    private static <S> Function<S, String> checked(
            String step, Function<S, String> select, Map<String, String> routes) {
        return state -> {
            String label = select.apply(state);
            String next = label == null ? null : routes.get(label);
            if (next == null) throw new WorkflowDefinitionException("Step " + step + ": unknown label");
            return next;
        };
    }

    @Override
    public void timer(String local, Duration delay, String next) {
        begin(local);
        require(local, "delay", delay);
        positive(local, delay, "delay");
        edges.put(local, List.of(edge(local, "next", next)));
        operations.add(builder -> builder.timer(resolve(local), delay).toStep(resolve(next)));
    }

    @Override
    public void timerAt(String local, Function<S, Instant> fireAt, String next) {
        begin(local);
        require(local, "timer resolver", fireAt);
        stateTimers.add(resolve(local));
        edges.put(local, List.of(edge(local, "next", next)));
        operations.add(builder -> builder.timerAt(resolve(local), fireAt).toStep(resolve(next)));
    }

    /** In a DAG with nonempty successor lists, one source at entry implies every path reaches an exit. */
    private void validateGraph() {
        if (edges.isEmpty()) throw invalid("empty fragment");
        var incoming = new LinkedHashMap<String, Integer>();
        edges.keySet().forEach(local -> incoming.put(local, 0));
        Set<String> unused = new HashSet<>(exits.keySet());
        edges.forEach((from, targets) -> {
            for (Edge edge : targets) {
                String target = edge.target();
                if (target.startsWith("@")) {
                    String exit = target.substring(1);
                    if (!exits.containsKey(exit)) throw invalid("unknown exit at " + from + " " + edge.role());
                    unused.remove(exit);
                } else {
                    if (!incoming.containsKey(target)) throw invalid("unknown local at " + from + " " + edge.role());
                    incoming.merge(target, 1, Integer::sum);
                }
            }
        });
        if (!unused.isEmpty()) throw invalid("unused exit " + unused.iterator().next());
        var queue = new ArrayDeque<String>();
        if (incoming.get("entry") == 0) queue.add("entry");
        int visited = 0;
        while (!queue.isEmpty()) {
            visited++;
            for (Edge edge : edges.get(queue.remove())) {
                String target = edge.target();
                if (!target.startsWith("@") && incoming.merge(target, -1, Integer::sum) == 0) queue.add(target);
            }
        }
        if (visited != edges.size()) throw invalid("cycle or unreachable operation");
        decisions.forEach((local, routes) -> {
            routes.replaceAll((label, target) -> resolve(target));
            resolvers.put(local, resolverId(resolve(local), routes));
        });
    }

    void emit(WorkflowBuilder<S> builder) {
        operations.forEach(operation -> operation.accept(builder));
    }

    /** Hash the sorted, resolved routes with unambiguous length framing independent of JVM and locale. */
    private static String resolverId(String step, Map<String, String> sorted) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update("workflow-step-routes-v1".getBytes(StandardCharsets.UTF_8));
            sorted.forEach((label, target) -> {
                update(digest, label);
                update(digest, target);
            });
            return step + ".resolver.v1." + HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void update(MessageDigest digest, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(bytes.length).array());
        digest.update(bytes);
    }
}
