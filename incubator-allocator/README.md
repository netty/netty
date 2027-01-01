# netty-incubator-allocator

An opt-in `ByteBuf` allocator for Netty that frees memory your application no longer uses.

Try it if your application runs out of direct memory, or keeps holding a lot of it after a burst of traffic.

**Incubating:** names, settings and defaults can change in any release, bugfix releases included.

## How to enable it

1. Add `io.netty:netty-incubator-allocator`, in the same version as your other Netty jars.
2. Start Java with:
   ```
   -Dio.netty.allocator.type=pagestore
   --enable-native-access=ALL-UNNAMED
   ```
   Leave `--enable-native-access` out on Java 22 or older. On Linux it lets the allocator use `mmap`, a way to request
   memory directly from Linux. The allocator can then give more unused memory back.
3. On Java 9 to 24, or with `--sun-misc-unsafe-memory-access=allow`, add these two as well. Without them, threads can
   wait for seconds when direct memory runs out:
   ```
   --add-opens=java.base/java.nio=ALL-UNNAMED
   -Dio.netty.tryReflectionSetAccessible=true
   ```
4. Only if you run Netty on the module path (`--module-path`): also add `--add-modules io.netty.incubator.allocator`,
   and replace `ALL-UNNAMED` by `io.netty.incubator.allocator` in step 2 and by `io.netty.common` in step 3.
5. Print `ByteBufAllocator.DEFAULT.getClass()`. It must be `io.netty.incubator.allocator.AdaptiveByteBufAllocator`, the
   class of this allocator. If the module is missing, Netty logs a warning and uses its normal allocator.

The call below returns how much direct memory the allocator holds. With the settings above, the number should start to
fall within about 20 seconds after a burst:
```java
((ByteBufAllocatorMetricProvider) ByteBufAllocator.DEFAULT).metric().usedDirectMemory()
```

## Settings

| Setting | Default | What it does | What it costs |
|---|---|---|---|
| `io.netty.allocator.pagestore.purgeDelay` | 16000 (ms) | About how long unused memory is kept. Some memory can be freed after about a quarter of this time; memory cached for quick reuse takes longer. On a busy machine, or with `purgeWhenIdle=false`, it can take longer still. Allowed: 1000 to 600000. | Lower: more work when the next burst comes, and the background thread runs more often. Higher: more memory held between bursts. |
| `io.netty.allocator.pagestore.purgeWhenIdle` | `true` | `true`: memory is also freed while your application allocates nothing. `false`: only while it allocates. | `true`: a background thread, and an extra task on each event loop that used memory. `false`: after a burst, memory goes back more slowly, in small steps, and only while buffers are allocated. |
| `io.netty.allocator.pagestore.mmap` | `true` | `true`: requests direct memory directly from Linux, so more of it can be given back. Ignored unless you run Linux (x86_64 or aarch64), Java 23 or later and the second flag of step 2. The debug log of `io.netty.incubator.allocator` says if it is used. | Can be slower in some cases, see What to expect and Known limits. |

## What to expect

- **Using memory again is cheap.** With steady traffic, new buffers mostly take memory that earlier ones released.
- **A burst after a pause can be slower.** Memory that nobody used for a while is freed. This can start after about
  a quarter of `purgeDelay`, by default 4 seconds; memory cached for quick reuse takes longer. The first write to new
  memory is slow, because the operating system provides it piece by piece. You notice it most when one thread fills a
  lot of memory.
- If that is too slow and you have memory to spare, set `purgeDelay` to more than four times the pause between bursts.

With `mmap`, the size of a direct buffer decides the price:

| Direct buffer | Memory pages | What you get |
|---|---|---|
| smaller than about 32 MiB | small (usually 4 KiB) | Unused memory can go back in small pieces. But it can be slower than with huge pages, which mimalloc 3 for example uses: somewhat when a lot of memory is in use, and much in a burst after a pause. |
| about 32 MiB or larger | asks Linux for huge ones (usually 2 MiB), but may get small ones, and always does if `/sys/kernel/mm/transparent_hugepage/enabled` shows `[never]` | With huge pages, new memory can fill much faster. But every new buffer needs new memory, see Known limits. |

## Known limits

**For everyone**

- The threads that allocate buffers also free unused memory, event loops included. They do it in small steps, but when
  direct memory runs out, a thread that needs more frees all the unused memory it can get, which can take much longer.
- If buffers are often released by another thread than the one that allocated them, direct memory can run out sooner
  than with Netty's normal allocator. If that happens, set a larger `-XX:MaxDirectMemorySize`, or a larger
  `-Dio.netty.maxDirectMemory` if you use that one.

**If you use direct buffers of about 32 MiB or more**

- Every release frees the memory, so a new buffer takes longer to fill than one you keep. The release can block that
  thread, even an event loop, for milliseconds: the larger the buffer, the longer. Other threads that request or free
  memory at that moment may have to wait too. If you can, keep such a buffer and use it again.
- With huge pages, a buffer you write only in small, scattered parts can take up its full size in memory.

**If your maximum Java heap is 512 MiB or less** (without `-Xmx`, also in containers with up to 2 GiB of memory)

- With `mmap`, direct buffers of about 256 KiB to 1 MiB can be much slower when many threads use them at once, but the
  process stays smaller. If speed matters more to you, set `mmap` to `false`.

**With `mmap`** (Linux, Java 23 or later, started with `--enable-native-access`)

- One small direct buffer still in use can keep up to 2 MiB of memory from being freed.
- On Linux before 6.17 (see `uname -r`), threads that request, free or first use memory can wait for milliseconds while
  the allocator gives memory back, mostly after a large burst. If you see new latency spikes, try setting `mmap` to
  `false` (untested), unless they come from buffers of about 32 MiB or more.
- The process keeps address space after the memory in it went back, so its virtual size (`VIRT` in `top`) stays high.
  This is not memory in use.

**Without `mmap`**

- One buffer still in use can keep up to 4 MiB of memory from being freed.
- The process can stay large even after `usedDirectMemory()` fell: the C library of the system (glibc on most
  Linux systems) may keep the memory.

**If you use one of these**

- `AutoScalingEventExecutorChooserFactory`, which suspends idle event loops: `purgeWhenIdle` can cancel the suspension
  of a loop that used memory, or wake a suspended loop. Its thread may then stay although it has nothing to do. Set
  `purgeWhenIdle` to `false` to avoid that. The price: unused memory goes back only while your application allocates
  buffers, and more slowly.
- `-Dio.netty.maxDirectMemory=0`: with `mmap`, nothing limits how much direct memory is taken, not even
  `-XX:MaxDirectMemorySize`.
- A GraalVM native image: `mmap` is not used. On Java 25, build the image with `-H:+SharedArenaSupport`, or only the
  garbage collector frees direct memory.

How it works inside, for contributors and AI agents: [ARCHITECTURE.md](ARCHITECTURE.md).

Many design ideas come from [mimalloc](https://www.microsoft.com/en-us/research/publication/mimalloc-free-list-sharding-in-action/).
