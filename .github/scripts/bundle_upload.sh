#!/bin/bash
# ----------------------------------------------------------------------------
# Copyright 2025 The Netty Project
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
    echo "Expected bundle-name"
    exit 1
fi

if [ -z "$MAVEN_CENTRAL_USERNAME" ] || [ -z "$MAVEN_CENTRAL_PASSWORD" ]; then
    echo "Expected MAVEN_CENTRAL_USERNAME and MAVEN_CENTRAL_PASSWORD to be set in the environment"
    exit 1
fi

# Generate the correct Bearer.
# The credentials are passed as arguments to printf and never as part of its format, and base64 is
# unwrapped as it would otherwise split the header value.
# See https://central.sonatype.org/publish/publish-portal-api/
BEARER=`printf '%s:%s' "$MAVEN_CENTRAL_USERNAME" "$MAVEN_CENTRAL_PASSWORD" | base64 | tr -d '\n'`

# Upload a previous build bundle.
# See https://central.sonatype.org/publish/publish-portal-api/
curl --fail-with-body --request POST \
  --header "Authorization: Bearer $BEARER" \
  --form "bundle=@$1" \
  https://central.sonatype.com/api/v1/publisher/upload
