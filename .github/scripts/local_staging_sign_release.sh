#!/bin/bash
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
set -e

if [ "$#" -ne 1 ]; then
    echo "Expected local staging directory"
    exit 1
fi

if [ -z "$GPG_KEYNAME" ] || [ -z "$GPG_PASSPHRASE" ]; then
    echo "Expected GPG_KEYNAME and GPG_PASSPHRASE to be set in the environment"
    exit 1
fi

# Sign the same files as gpg:sign would do, so everything except the checksums and the maven metadata.
FILES=$(find "$1" -type f ! -name '*.asc' ! -name '*.md5' ! -name '*.sha1' ! -name '*.sha256' ! -name '*.sha512' \
    ! -name 'maven-metadata*')

if [ -z "$FILES" ]; then
    echo "Nothing to sign in $1"
    exit 1
fi

while IFS= read -r FILE
do
  printf '%s' "$GPG_PASSPHRASE" | gpg --batch --yes --pinentry-mode loopback --passphrase-fd 0 \
      --local-user "$GPG_KEYNAME" --armor --detach-sign "$FILE"
done <<< "$FILES"
