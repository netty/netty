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

# Stop when a command fails, like set -e in release_rollback.sh.
$ErrorActionPreference = "Stop"
$PSNativeCommandUseErrorActionPreference = $true

# $args[0] (release.properties) is not read here: release:rollback finds release.properties in the working directory.
# The argument stays so that the workflows, which are shared by the release branches, can call the scripts of
# every branch with the same arguments.
$repository=$args[1]
$branch=$args[2]
$url = "git@github.com:" + $repository + ".git"
# The workspace is uploaded without .git/config, so there is no remote yet.
git remote add origin $url
git fetch
git checkout $branch
# This also removes the tag.
mvn -B --file pom.xml release:rollback
