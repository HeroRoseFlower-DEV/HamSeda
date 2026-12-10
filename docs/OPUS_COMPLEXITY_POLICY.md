# Opus encoder complexity policy

Last reviewed: 2026-12-09

## 1. Objective

Keep the existing low-latency voice format and select the highest Opus encoder
complexity that the current phone can sustain without spending an unsafe share
of each 20 ms frame budget. Preserve the audio stream and protocol while
adapting only the encoder's analysis complexity.

This policy does **not** infer a phone's processing capability from Android
version alone. SDK level selects a conservative starting point; measured
per-frame execution time controls the live value.

## 2. Unchanged voice profile

- Official, hash-pinned Xiph libopus 1.6.1.
- `OPUS_APPLICATION_VOIP` for speech intelligibility at a given bitrate.
- 48,000 Hz, mono, signed PCM16.
- 960 samples per frame = 20 ms.
- 32,000 bit/s target bitrate.
- Voice signal hint, maximum allowed bandwidth Fullband (the encoder may still
  select a lower bandwidth), VBR, DTX, and in-band FEC with a 15% packet-loss
  hint.
- No change to frame format, protocol v7, ECDH/SAS, encryption, or transport.

The complexity controller does not change bitrate, sample rate, frame duration,
FEC, DTX, signal hint or bandwidth when adapting.

## 3. libopus complexity facts

The official libopus 1.6 encoder control documents `OPUS_SET_COMPLEXITY` as a
computational-complexity setting from 0 through 10 inclusive; 10 is the highest
complexity. The reference encoder defaults to 10. The control can be changed
while a stream is active; HamSeda serializes it with `opus_encode()` and
applies it at an encoded-frame boundary.

A larger number means more encoder computation/analysis. It must not be
interpreted as a linear quality scale, nor as a guaranteed audible improvement
on every speech signal. The benchmark therefore records timing and packet
size, while intelligibility still requires listening tests on real phones.

Official references:

- Encoder complexity control: https://opus-codec.org/docs/opus_api-1.6/group__opus__encoderctls.html
- Encoder API and VOIP application: https://opus-codec.org/docs/opus_api-1.6/group__opus__encoder.html
- Opus reference implementation header: https://github.com/xiph/opus/blob/main/include/opus.h
- Android per-thread CPU timing and unsupported-clock return value: https://developer.android.com/reference/android/os/Debug#threadCpuTimeNanos()

## 4. Cold-start policy across Android APIs

Every supported Android API (26 and newer) starts at complexity **10**, which
is the official libopus default and maximum-complexity setting. There is no
static API-level reduction. This avoids treating Android version as a hardware
benchmark: an older flagship on Android 8 can be faster than a low-end phone
on Android 13, and the same phone can run slower when thermally throttled or
under background load.

The runtime governor, not an API-to-complexity lookup table, moves each device
between complexity 4 and 10 from measured P95 CPU and wall time.

## 5. Runtime adaptation

### Measurement window

- Measure the native `opus_encode()` call on the capture thread.
- CPU time: `Debug.threadCpuTimeNanos()`, which measures CPU time consumed by
  the current thread. If the OS/kernel does not provide a usable value, fall
  back to wall time.
- Wall time: `System.nanoTime()` around the native encode call.
- Evaluate 50 successful frames per window = 1 second at 20 ms/frame.
- Use the 95th percentile of each window rather than reacting to one isolated
  maximum.
- Count voiced/active frames (PCM peak at least 256) so silence/DTX does not
  cause the controller to raise complexity based only on cheap silent frames.

### Decision thresholds

When the per-thread CPU clock is reliable, **CPU time is the control signal**.
Wall time remains in diagnostics, but a scheduler pause or thread pre-emption
must not lower codec quality when the encoder itself did not consume CPU.
Only when `Debug.threadCpuTimeNanos()` is unavailable does the controller use
wall time as the fallback signal.

| Condition | Action |
|---|---|
| Any single frame consumes at least 12 ms of CPU time (or 16 ms wall time on the fallback clock) | Immediate emergency step down by 2 before the next encode; do not wait for a full window. |
| CPU P95 at least 6 ms (or fallback wall P95 at least 10 ms) in 2 consecutive 1-second windows | Step down by 1. |
| CPU P95 at most 2.5 ms (or fallback wall P95 at most 5 ms), with at least 20 active frames, for 8 consecutive windows | Step up by 1. |
| Values between the pressure and headroom bands | Hold the current value and reset the headroom streak. |

- Minimum complexity: 4. This is the quality floor for the automatic policy.
- Maximum complexity: 10.
- Increases are deliberately slower than decreases. The controller therefore
  responds quickly to overload and only spends more CPU after sustained,
  voiced-signal headroom.
- Changes use `OPUS_SET_COMPLEXITY` on the existing encoder. The encoder is not
  recreated, so predictive state and packet continuity are preserved.
- The learned complexity is retained when the codec is reset for another
  session on the same codec instance; measurement windows are cleared.

### Why these thresholds

A 20 ms frame is the real-time cadence. CPU thresholds reserve most of
that interval for capture scheduling, PCM inspection, queueing and transport.
Wall time is used only when the platform cannot report per-thread CPU time;
otherwise waiting caused by unrelated scheduler activity is not misattributed
to encoder complexity. The emergency limit protects the next frame deadline.
The upgrade threshold requires substantial spare CPU capacity and sustained
actual speech activity. These are engineering guardrails, not universal Opus
or Android guarantees; real-device benchmark data may justify future retuning.

## 6. Device benchmark and diagnostics

The instrumentation test
`benchmarksEncoderComplexitiesFourThroughTenOnThisDevice` runs the packaged
libopus build at complexity 4, 5, 6, 7, 8, 9 and 10 using a deterministic
speech-like 48 kHz mono stream. It warms each encoder, then records 120 frames
of CPU P50/P95, wall P50/P95 and average packet size. It also checks that the
encoder and decoder work at every tested level. It does not impose emulator
timing thresholds because hosted-emulator speed is not representative of a
physical handset.

The live capture diagnostic reports:

- current complexity;
- CPU encode P95 and wall encode P95;
- active frames in the 50-frame window;
- controller decision (hold, pressure-watch, sustained-pressure-down,
  hard-pressure-down, headroom-watch, sustained-headroom-up, or floor/ceiling).

Run the benchmark on at least:
- one Android 8/9 device (API 26–28);
- one Android 10–12 device (API 29–32);
- one Android 13+ device (API 33+);
- where possible, both a low-end and a flagship SoC on the same Android API.

Record exact phone model, SoC, Android build/API, app commit, thermal/battery
state, and benchmark log. Compare both CPU and wall distributions. Then do
two-way listening tests for intelligibility, clipping, gaps, and battery/heat.
Do not declare a whole Android version range optimal from one emulator or one
phone.

## 7. Automated coverage

- JVM tests exercise API cold-start bands, one-window hysteresis, sustained
  pressure downgrade, immediate hard-pressure downgrade, gradual upgrade,
  silence not triggering upgrades, floor protection, and the 50-frame window.
- Instrumentation verifies the live JNI setter/getter changes the effective
  libopus complexity without encoder recreation.
- Instrumentation benchmarks all supported policy levels on the actual runtime.
- GitHub Actions runs the benchmark on its API 35 emulator; the manual
  minimum-SDK workflow runs it on API 26. Both are useful build/runtime checks,
  but neither substitutes for physical-device performance and listening data.

## 8. Limitations

- SDK level is a poor proxy for SoC speed, CPU governor, thermal throttling,
  background load, and OEM firmware.
- Complexity is a CPU/analysis setting, not a codec bitrate setting and not a
  direct quality percentage.
- Synthetic benchmark audio is useful for repeatable comparisons but does not
  represent every voice, microphone, room, or noise condition.
- The governor intentionally stops at complexity 4 to avoid unbounded quality
  degradation. If a device still cannot meet the frame budget at 4, its logs
  must be treated as a device-performance issue rather than silently lowering
  the codec further.
