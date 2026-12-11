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
# Regenerates the LZ4 frame format test vectors used by Lz4FrameDecompressorTest with the reference lz4 command
# line tool (generated with lz4 v1.10.0). Run from this directory:
#
#   nix shell nixpkgs#lz4 -c ./generate.sh
#
# Inputs:
#   text.txt   - not checked in; Lz4FrameDecompressorTest regenerates it: the lines "<n> netty lz4 frame test line"
#                for n = 1..TEXT_LINES. Large enough to need several 64 KiB blocks.
#   big.txt    - not checked in; Lz4FrameDecompressorTest regenerates it: BIG_REPEAT copies of the first 1000
#                lines of text.txt. Larger than 1 MiB, but compresses well.
#   random.bin - checked in; 1000 random bytes, which lz4 stores as an uncompressed block.
#   random-repeat.bin - not checked in; Lz4FrameDecompressorTest regenerates it: RANDOM_REPEAT copies of
#                random.bin. With linked blocks, each block starts with matches into the block before it.
set -euo pipefail

TEXT_LINES=3000
BIG_REPEAT=40
RANDOM_REPEAT=300

seq 1 "$TEXT_LINES" | awk '{ print $1 " netty lz4 frame test line" }' > text.txt
for _ in $(seq 1 "$BIG_REPEAT"); do head -n 1000 text.txt; done > big.txt
if [ ! -e random.bin ]; then
  head -c 1000 /dev/urandom > random.bin
fi
for _ in $(seq 1 "$RANDOM_REPEAT"); do cat random.bin; done > random-repeat.bin

c() { lz4 -q -f -1 "$@"; }

# One frame per block maximum size (content checksum enabled, the lz4 default). lz4 lowers the block maximum size
# when the whole input fits a smaller block, so the larger sizes use big.txt (more than 1 MiB).
c -B4 text.txt text-B4.lz4
c -B5 big.txt big-B5.lz4
c -B6 big.txt big-B6.lz4
c -B7 big.txt big-B7.lz4
# Optional fields.
c -B4 --content-size text.txt text-B4-content-size.lz4
c -B4 -BX text.txt text-B4-block-checksum.lz4
c -B4 --no-frame-crc text.txt text-B4-no-frame-crc.lz4
c -B4 -BX --content-size --no-frame-crc text.txt text-B4-block-checksum-content-size.lz4
# Incompressible data, stored as an uncompressed block.
c -B4 -BX --content-size random.bin random.lz4
# Empty input: a frame without blocks.
: > empty.txt
c empty.txt empty.lz4
# Two concatenated frames.
cat text-B4.lz4 random.lz4 > concatenated.lz4
# Skippable frames (magic 0x184D2A50 and 0x184D2A5F, little endian, then the payload length) around a frame.
{
  printf '\x50\x2a\x4d\x18\x05\x00\x00\x00hello'
  cat random.lz4
  printf '\x5f\x2a\x4d\x18\x00\x00\x00\x00'
} > skippable.lz4
# Linked blocks: blocks may reference the data of the blocks before them.
c -B4 -BD text.txt text-B4-linked.lz4
# lz4 only links blocks of the 64 KiB block maximum size, so all linked vectors use -B4.
c -B4 -BD -BX --content-size random-repeat.bin random-repeat-B4-linked.lz4
# Legacy format, not supported.
c -l text.txt text-legacy.lz4

# Check that lz4 reads every vector back.
for f in big-B5 big-B6 big-B7; do
  lz4 -q -d -c "$f.lz4" | cmp - big.txt
done
for f in text-B4 text-B4-content-size text-B4-block-checksum text-B4-no-frame-crc \
         text-B4-block-checksum-content-size text-B4-linked text-legacy; do
  lz4 -q -d -c "$f.lz4" | cmp - text.txt
done
lz4 -q -d -c random.lz4 | cmp - random.bin
lz4 -q -d -c random-repeat-B4-linked.lz4 | cmp - random-repeat.bin
lz4 -q -d -c skippable.lz4 | cmp - random.bin
cat text.txt random.bin | cmp - <(lz4 -q -d -c concatenated.lz4)
lz4 -q -d -c empty.lz4 | cmp - empty.txt

rm text.txt big.txt random-repeat.bin empty.txt
