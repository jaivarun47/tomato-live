# Phase 9 workload execution

## Windows PowerShell

Start Docker Desktop with Linux containers. Install Python 3.11 or later and check `py -3 --version`. Run from the repository root in a child PowerShell process so the disposable project settings stay in that process.

```powershell
powershell.exe -NoProfile -File tools/load/run-phase9.ps1 -Profile smoke
powershell.exe -NoProfile -File tools/load/run-phase9.ps1 -Profile g2
powershell.exe -NoProfile -File tools/load/run-phase9.ps1 -Profile evaluation
```

Run in that order and check the smoke result before continuing. Add `-PythonExe 'C:\path\to\python.exe'` to select an installed interpreter, `-DockerContext desktop-linux` to choose a context or `-Report target/phase9/evaluation-repeat` to retain a second run. The wrapper makes a uniquely named `tomato-phase9-*` project for each run, uses a free loopback port and generated local keys, and removes that project's containers and volumes afterward. The output keeps a JSON and a Markdown report. `target/` is already ignored by Git. AI stays off for every workload.

## Profiles and assumptions

| Profile | Riders | Restaurants | Customers | Orders | Submission window | Tracked orders |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| Smoke | 6 | 2 | 4 | 8 | 4 s | 4 |
| G2 | 100 | 20 | 40 | 200 | 60 s | 18 |
| Evaluation | 100 | 20 | 50 | 300 | 120 s | 24 |

One tracked order has two subscribers. One disconnects after its initial snapshot and reconnects once the rider accepts. Each rider polls about every 1.5 seconds and pings about every five seconds, with staggered starts. A rider can queue up to the server-issued capacity through accepted offers and services those orders sequentially. Idle riders move between nearby points. On an assignment, they travel from their current position to its restaurant at 20 km/h, wait through a short pickup handoff, and travel to the delivery point. Minimum leg durations are three and five seconds. They ping upon arriving at either point before updating status. The default restaurant preparation takes two to six seconds. The default initial rider and delivery radii are 120 m and 160 m around the test center. This intentionally models one compact neighborhood.

The simulator uses a seeded random generator for synthetic points and preparation durations. PostgreSQL supplies actual evaluator restaurant positions for verified pickup. Evaluator actor IDs, restaurant jitter, task scheduling and server timing can vary between runs.

## Configuration

For advanced options, run `py -3 -B tools/load/simulator.py --help`. Direct execution uses `PHASE9_WEBHOOK_SECRET` for the authorized test project's webhook signing key. Use an isolated environment with evaluator provisioning enabled. Without `--compose-project` the simulator can run HTTP-only with `--support-samples 0`. That mode uses the configured center as an approximate pickup point and omits the independent database and dispatch-counter verification. The wrapper runs with both enabled.

| Option | Purpose |
| --- | --- |
| `--base-url` | Application URL. The wrapper sets it from the project's loopback port. |
| `--riders`, `--restaurants`, `--customers`, `--orders`, `--capacity` | Actor and workload size. The default rider capacity is 2. |
| `--submission-seconds` | Time from first to last scheduled order submission. |
| `--lat`, `--lng`, `--rider-radius-m`, `--delivery-radius-m` | Synthetic geographic distribution. |
| `--ping-seconds`, `--offer-poll-seconds`, `--speed-kmh` | Rider movement and observation timing. |
| `--prep-min`, `--prep-max`, `--pickup-min`, `--delivery-min`, `--handoff-seconds` | Preparation and minimum rider timing in seconds. |
| `--workers`, `--subscribers`, `--support-samples` | Bounded HTTP executor size, active observer workload and representative support checks. |
| `--http-timeout`, `--timeout` | HTTP socket timeout and workload deadline, in seconds. Default workload deadline is 360 seconds. |
| `--seed`, `--report` | Reproducibility seed and output prefix. |

In PowerShell, pass custom arguments to the wrapper as an array from a separate PowerShell session.

```powershell
& .\tools\load\run-phase9.ps1 -Profile smoke -Report target/phase9/smoke-seed-24 `
    -SimulatorOptions @('--seed', '24', '--workers', '12')
```

## Compare the results

- **Time.** Submission tracks when the first and last creation jobs were queued. Last creation acknowledgement and time to final delivery are separate. The drain duration begins at the final creation acknowledgement. Only the reported `completed_by_120s` count completed by the evaluation submission boundary.
- **Dispatch.** Server READY-to-offer and READY-to-assignment use the order's READY update timestamp and committed PostgreSQL offer timestamps. Client discovery starts from its READY request and includes the polling wait. Discovery-to-accept includes the HTTP acceptance. Order completion starts at creation acknowledgement. HTTP durations measure an individual executor thread's request, including response transfer.
- **Capacity.** The simulator reads occupancy during load. Its final read-only query reconstructs overlapping half-open intervals from offer creation through expiry or delivery. Reservation and accepted occupancy are one continuous interval for an accepted offer. PostgreSQL constraint and lock-based race evidence complements sampled readings. See the qualification report for limitations.
- **Tracking.** Propagation matches an SSE position against a recent recorded rider ping from the same rider. GEO quantization and application polling permit coalescing. An unmatched eligible ping did not have a separately identifiable snapshot for that subscriber. Initial snapshots, assignment, movement, ETA, reconnect and terminal closure have their own checks.
- **HTTP outcomes.** Intentional 403 and 409 responses from authorization and transition checks, and 404 for counters that have not yet been registered, remain visible in the report. Unexpected statuses and transport errors fail the run.

## Profile D

Use the existing full suite for the deterministic concurrency and recovery profile. It starts its own PostgreSQL and Redis containers on ephemeral ports. It tests scenarios involving database locks, true offer expiration, Redis interruption, and an application restart with pending dispatch work.

```powershell
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B -ntp verify
```

Add `-o` when the local Maven cache is populated. Point `JAVA_HOME` at a Java 21 JDK. [Qualification results](phase-9-report.md)
