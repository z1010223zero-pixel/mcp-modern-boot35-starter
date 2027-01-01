# Loopback benchmarks and streaming backpressure

These are local, single-node measurements on Windows 11 amd64 with Oracle JDK 21.0.2,
Maven 3.9.8, Spring Boot 3.5.16 and embedded Tomcat 10.1.55. They do not guarantee
production capacity. The client and server share a JVM, with no TLS, authentication,
external network or downstream business service.

## Reproduce

Run either command from the repository root. The second includes the benchmark
in the full starter suite and installs the starter locally.

```sh
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B "-Dmaven.repo.local=.m2-cache" "-Dtest=McpModernBackpressureAndLatencyBenchmarkTest" test
mvn -f starter/mcp-modern-boot35-starter/pom.xml -B "-Dmaven.repo.local=.m2-cache" install
```

Look for the lines beginning with `JSON n=`, `SSE cap=` and `Codec n=` in Maven
output. The durations below are Surefire times for the benchmark class, including
server startup and shutdown. They exclude Maven build time and other tests.

## Local results

| Run | JSON p50 | p95 | p99 | JSON requests/s | Seal ops/s | Open ops/s | Class time |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Focused test | 3.082 ms | 4.437 ms | 6.343 ms | 283.56 | 32,214.77 | 24,609.73 | 4.418 s |
| Starter install | 2.611 ms | 4.933 ms | 5.878 ms | 322.38 | 36,093.26 | 32,423.32 | 4.299 s |

Both runs completed 100 measured JSON calls with zero failures. Each SSE check
produced two successful completions and one expected rejection.

### What the test measures

- **JSON** — A single HTTP/1.1 client sends sequential `tools/call` requests for
  `ping` to `POST /mcp` on a random port at `127.0.0.1`. After 16 warm-up calls,
  the test times each send through full body receipt. It reports the 50th, 95th
  and 99th sorted samples. Throughput includes response validation. With only
  100 samples, the tail percentiles are sensitive to scheduling and JVM warm-up.
- **SSE** — With `max-concurrency=1` and `max-queue-capacity=0`, a latch holds
  the first worker. The overlapping request returns an SSE tool error containing
  `STREAM_OVERLOADED` without entering the worker. After the first response
  completes, a third call succeeds using the reclaimed slot.
- **Request state** — A rotating HMAC codec signs with one primary key and accepts
  two additional verification keys. After 150 warm-up rounds, separate batches
  time 1,500 seals of `page=42` and 1,500 opens of three pre-signed tokens in
  round-robin order. Each key accounts for 500 opens, exercising both fallback
  positions. The test checks every output outside the timed batches.

CI checks response correctness, rejection, slot reuse and positive finite rates.
There is no pass/fail threshold for latency, throughput or benchmark duration.
