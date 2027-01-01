# How the page-store allocator works

A pooling `ByteBufAllocator` that gives back memory that was not used for a while. Threads allocate from a `Heap`, and
all heaps borrow their memory from one `PageStore`. Direct memory and memory on the Java heap have a set of both each.

All is in the package `io.netty.incubator.allocator`. Open first `AdaptivePoolingAllocator` (picks the heap), `Heap`
and `SizeClassMagazine` (chunks, allocation, release), then `PageStore`, `Segment` and `Region` (where memory comes from
and how it goes back), then `SizeClassTable` and `PageStoreConfig` (sizes, delays). `io.netty.buffer` has an
`AdaptivePoolingAllocator` too: do not mix them up.
`MmapRegionSource` and `LinuxMmapLinker` call `mmap`, `Roots` makes the buffer behind a region, and `PageStoreJfr` and
the `*Event` classes are for JFR.

## The parts
| Part | Class | Size |
|---|---|---|
| region | `Region` | With `mmap`: 64 segments by default. Without it, and always on the Java heap: one segment |
| segment | `Segment` | 4 MiB, on the Java heap one slice less. In low-memory mode 2 MiB instead of 4 |
| slice | a bit in `Segment.free` | 64 KiB |
| span | none: a place and a length | Consecutive slices of one segment, claimed and freed together |
| chunk | `SizeClassedChunk` | A span cut into slots of one size class. `SizeClassTable.chunkLengths`: 1, 8 or 32 slices in a segment of 64 |
| slot | `SlotFreeList` of the chunk | One of `SizeClassTable.SIZES`: 32 bytes to 132 KiB |
| buffer | `AdaptiveByteBuf` | A slot, or a span (`LargeSpanChunk`), or whole segments or memory of its own (`OneShotChunk`) |
| own heap | `Heap` with an `owner`, no lock | One per event loop, closed when its thread ends. With `useCacheForNonEventLoopThreads` one per `FastThreadLocalThread` |
| stripe | `Heap` with a `lock`, no owner | Shared by all other threads. `tryExpandStripes` adds more when all are busy |

A `Heap` has a `SizeClassMagazine` per size class. It owns chunks, never segments. Low-memory mode (`IS_LOW_MEM`, up to
512 MiB of Java heap) has one stripe, by default no own heaps, and chunks only up to `LOW_MEM_MAX_SIZE_CLASS`. A larger
buffer has memory of its own; only above `MAX_POOLED_BUF_SIZE`, and with `mmap`, it is a span or whole segments.

## Allocation
`AdaptivePoolingAllocator.allocate` picks the heap: `Heap.allocateOwned` of the thread's own, else `allocateShared`,
which calls `Heap.tryAllocate` on one stripe after another, waiting for none. If all are busy: `allocateOneShot`. In the
heap:
1. `SizeClassMagazine.allocate` takes a slot of the `current` chunk.
2. If it has none, `allocateSlow` applies the notes (see Release), then tries `reusable`, `full` and a new span.
3. For a span, `PageStore.claimSpan` takes free slices with a CAS on `Segment.free`, and calls `addRegion` if it finds
   none. With `mmap`, `Segment.commitSpan` charges slices that had no memory to Netty's direct memory counter.
4. A buffer above the size classes skips 1 and 2: `Heap.allocateLarge` claims a span for it alone. Above a segment, it
   uses no heap: `allocateOneShot` calls `PageStore.claimSegments` (`mmap`, up to a region) or `PageStore.allocateOwn`.

## Release
`AdaptiveByteBuf.deallocate` calls `Chunk.release`.
- **By the owner:** `releaseSlotExclusive` puts the slot back. `SizeClassMagazine.slotReturned` moves the chunk from
  `full` to `reusable`. An empty chunk is kept (`keepEmpty`), or its span goes back to the store.
- **By another thread, or on a stripe:** `Heap.releaseFromNonOwner` does the same if it gets the stripe's lock. Else it
  puts the slot on the remote list (`SlotFreeList.pushRemote`) and leaves a note in `PendingChunks` for `applyNotes`.
- **Above the size classes:** any thread, no lock: `Segment.releaseSpan`, `Region.releaseSegments`, or a plain free.
- **After the heap closed:** a purge or a reclaim takes the span once all slots are back (`abandon`,
  `drainAbandonedChunks`).

## Who may change what
| State | Written by |
|---|---|
| `Heap`, its magazines and chunks, the local side of `SlotFreeList` | the owner thread, or the holder of `Heap.lock`; for the chunks of a closed heap, the holder of `AdaptivePoolingAllocator.abandonedLock`, for a stripe's together with its `Heap.lock` |
| `Heap.submitted` | the purge task sets it; the cleanup it submitted clears it, or the task if the event loop refuses |
| `SlotFreeList.remoteFreeList`, `PendingChunks`, `BufferPool.returned` | any thread adds, only the owner or lock holder takes |
| `Segment.free` | any thread, by CAS. Who clears a bit holds that slice until it sets the bit again |
| `Segment.committed`, `freedAt`, `everCommitted` | for each slice, only the thread that holds it |
| `PageStore.maps` | any thread, by CAS. Only hints for a claim: the truth is `Segment.free` |
| `PageStore.regions`, `mmap`, `regionSegments` | the holder of `PageStore.lock` |
| `PageStore.purging` | a CAS to 1 makes a thread the purger. Only the purger writes the position of the sweep |
| `PageStore.purgeState` | any thread, by CAS: what waits for a purge, and whether the task is queued |

The locks are the `Heap.lock` of each stripe, then `abandonedLock` or `PageStore.lock`, never both, and the monitor of
`PurgeThread`, which can be taken with a `Heap.lock` or `abandonedLock` held. `purging` is not a lock: a thread that
finds it taken goes on, only `PageStore.close` waits.
- With a `Heap.lock` or `abandonedLock` held, only try a `Heap.lock` (`tryWriteLock`). With `abandonedLock` held, do not
  wait for `purging`: the purger may be waiting for `abandonedLock`.
- Holding one of these locks, do not call `PageStore.purgeIfDue` and do not log: a purge makes system calls, and a log
  appender can allocate from this allocator, or wait for a thread that does. So a stripe calls `Heap.purgeAfterUnlock`
  once unlocked. It logs what the purge throws, as the caller may already have its buffer.
- Free a region only after unlocking `PageStore.lock`, as `releaseIdleRegion` and `close` do.

## How memory goes back
Idle means unused for `PageStoreConfig.idleDelayNanos`, a quarter of the setting `purgeDelay`. First what, then when:
- **Idle chunks:** the empty chunks of an idle size class give their spans to the store (`releaseChunksIfIdle`).
- **Idle slices, with `mmap`:** `Segment.purgeIdle` claims them, gives their memory to Linux and frees them again.
  The region stays mapped until `PageStore.close`. A buffer of about 32 MiB or more (`HUGE_RUN_BYTES`) is purged by its
  release.
- **Idle regions, without `mmap`:** `PageStore.releaseIfIdle` frees the region, only as a whole.
- **On allocation:** `PageStore.purgeIfDue`, one thread at a time. A call gives back memory of one segment at most, and
  a later call goes on from there.
- **In `PageStore.PurgeTask`:** once per idle delay, it submits `Heap.run` to the event loops and cleans up the stripes.
  Every run calls `purgeIfDue` until all segments were visited, or another thread is purging.
- **`PurgeThread`** runs that task: one daemon thread for all stores. It sleeps a check interval (`purgeCheckNanos`),
  runs what is queued and ends once nothing is. The task queues itself again while memory waits, a stripe was in use or
  an event loop's heap is open. If it cannot start, a later allocation tries again.
- **At the direct memory limit:** `PageStore.reclaim` takes the empty chunks of the caller's heap, of the stripes it can
  lock and of closed heaps, then purges all that is free, whatever the delay. Only this purge runs with the caller's
  `Heap.lock` held.

## Rules for a change
- Three lists hold names: `reflect-config.json` the fields with an atomic updater, `Hidden` the methods that may block,
  `native-image.properties` the classes a native image must initialize at run time, such as those that read a setting.
- No new lock, shared write or object on the usual path of allocate, release or claim without a measurement and a
  maintainer's agreement. Rare work, such as cleaning up after a closed heap, belongs in the purge.
- Before you change size classes, chunk sizes or how long memory is kept, measure speed and held memory together: event
  loops and plain threads, release by the same and by another thread, with `mmap` and without. Report both.
- `ByteBufAllocatorAllocPatternBenchmark` and `ByteBufAllocatorLiveSetBenchmark` need `-p allocatorType=PAGESTORE`.
- Test the content of buffers and the memory in use, not the operating system. Look at internals only for a bug that was
  reproduced, and name it. Use a clock and an executor of the test: `PageStoreAllocators`, `PageStorePurgeTaskTest`.

## Tests
Prime the build cache as the root `AGENTS.md` says. All tests: `./mvnw -pl incubator-allocator test`. One execution of
`pom.xml`: `./mvnw -pl incubator-allocator test-compile surefire:test@test-low-memory`. Java 25 and later run them all;
on Java 23 and 24 add `-Ppagestore-mmap-tests`. Tests of `mmap` need Linux on x86_64 or aarch64, else they are skipped.
The [settings](README.md) are read once per JVM, so `pom.xml` has several executions. **A new test class does not run
until you add it there**, to `pagestore.tests.common`, `.unsafe` or `.lowMemory`, or to an execution of its own.
