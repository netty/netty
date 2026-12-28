#!/bin/bash
# ----------------------------------------------------------------------------
# Copyright 2021 The Netty Project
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

if [ "$#" -ne 3 ]; then
    echo "Expected release.properties file, repository name and branch"
    exit 1
fi

# $1 (release.properties) is not read here: release:rollback finds release.properties in the working directory.
# The argument stays so that the workflows, which are shared by the release branches, can call the scripts of
# every branch with the same arguments.

# The workspace is uploaded without .git/config, so there is no remote yet.
git remote add origin git@github.com:"$2".git
git fetch
git checkout "$3"
# This also removes the tag.
./mvnw -B --file pom.xml release:rollback
