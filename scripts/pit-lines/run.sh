#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Koivisto Capital Oy
# SPDX-License-Identifier: EUPL-1.2
set -euo pipefail

# Keep the locally built extension out of the shared Maven cache.
repo="$(mktemp -d "${TMPDIR:-/tmp}/pit-lines.XXXXXXXX")"
trap 'rm -rf "$repo"' EXIT
cache=(-Dmaven.repo.local="$repo" -Dmaven.repo.local.tail="$HOME/.m2/repository${PIT_HOST_CACHE:+,$PIT_HOST_CACHE}")
pit_version="$(sed -n 's/.*<pitest\.version>\([^<]*\)<.*/\1/p' pom.xml)"
export PIT_LINE_FILE="$PWD/target/pit-pr/lines.txt"

# The sandbox passes -o first when networking is disabled.
install_args=(-ntp -f scripts/pit-lines/filter.xml "-Dpitest.version=$pit_version")
if [[ ${1:-} == -o ]]; then install_args+=(-o); fi
./mvnw "${install_args[@]}" "${cache[@]}" install
if [[ -n ${PIT_HOST_CACHE:-} ]]; then
  # In Docker keep downloads in the private volume. Read the extension
  # from this run's repository and dependencies from the read-only host.
  cache=(-Dmaven.repo.local.tail="$repo,$PIT_HOST_CACHE")
fi
./mvnw "$@" "${cache[@]}" -Ppit-lines
