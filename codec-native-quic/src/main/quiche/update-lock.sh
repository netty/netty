#!/usr/bin/env bash
# ----------------------------------------------------------------------------
# Copyright 2026 The Netty Project
#
# The Netty Project licenses this file to you under the Apache License,
# version 2.0 (the "License"); you may not use this file except in compliance
# with the License. You may obtain a copy of the License at:
#
#   https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
# WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
# License for the specific language governing permissions and limitations
# under the License.
# ----------------------------------------------------------------------------
#
# Brings the Cargo.lock next to this script in line with quicheCommitSha and quicheBoringVersion in
# codec-native-quic/pom.xml. Run it after changing either of them, and review the diff of Cargo.lock.
#
#   update-lock.sh         only changes the crates that have to change
#   update-lock.sh --all   updates every crate to the newest compatible version
set -euo pipefail

here=$(cd "$(dirname "$0")" && pwd)
pom=$here/../../../pom.xml

pom_property() {
    sed -n "s|^ *<$1>\(.*\)</$1>\$|\1|p" "$pom"
}

repository=$(pom_property quicheRepository)
commit=$(pom_property quicheCommitSha)
boring=$(pom_property quicheBoringVersion)

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
cd "$work"

git init -q
git fetch -q --depth 1 "$repository" "$commit"
git checkout -q FETCH_HEAD

# The same pin that the build-quiche execution in the pom applies
sed "s/version = \">=4.19, <6\"/version = \"=$boring\"/" Cargo.toml > Cargo.toml.pinned
mv Cargo.toml.pinned Cargo.toml
if ! grep -qF "boring-sys = { version = \"=$boring\" }" Cargo.toml; then
    echo "Failed to pin boring/boring-sys to $boring, the dependency declaration in quiche probably changed." >&2
    exit 1
fi

if [ "${1:-}" = "--all" ]; then
    cargo generate-lockfile
else
    cp "$here/Cargo.lock" Cargo.lock
    cargo update --workspace
fi
cp Cargo.lock "$here/Cargo.lock"
