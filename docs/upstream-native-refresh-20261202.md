# Android upstream and native TUN refresh — 2026-12-02

## Fixed candidate inputs

- Application upstream: `986ab30e` (2.4.3); fork version 2.4.3.1, base code772.
- AndroidLibXrayLite: `e23aca42e775ea9c31dc4e37a3472927caa3b9cf`.
- HEV: `75dbc1e9ace6c70d3d1b94df7c283efe1de7effc` (2.20.0).
- Core: `07d8e195af9367f500abb0badc377a6e21a77eb3`, based on AndroidLib's
  upstream676eaf66; it does not adopt moving upstream main919d0ae8.
- Sing: `d8f209d2544f6d50d3fbfc51bc188d6469768e3c`, based on official
  f1dd9d4 (alpha.16), independently audited from the experimental Mac tree.

The application follows upstream's mobile/ViewModel/TV reorganization while
preserving testpre, saved profile fields, current-daemon-only downloads,
bounded geo concurrency, per-app search ordering and native backend settings.
Xdrive retains upstream's flow restriction and suppresses testpre in that actual
outbound. HEV's public fixture header follows upstream's move to hev-main.h.
SDK minor API and native build workflow inputs follow the merged upstream.

## Native equivalence and regression scope

The separate Sing patch ledger records retained/retired implementation details.
A plain local-jumbo frame must not acquire hardware GSO metadata. The final
capability guard and explicit test-double capabilities cover plain, checksum-only
and segmentation+checksum devices, IPv4/IPv6, timestamps, vector and contiguous
writers. Removing the guard in a test overlay fails eight checksum-only cases.
Native handoff, Vision/splice readiness, bounded TLS sniffing, testpre and Mac's
zero-default host policy remain unchanged in contract. Mac installation and
running TUN session are not changed by this Android adoption.

Sing [CI46793186093](https://github.com/Tozward/sing-tun/actions/runs/46793186093)
passes all three platforms, including Linux privileged offload, stream, memory,
local jumbo/fallback and lifetime checks. On the rooted Android16 arm64 device,
three repetitions in an isolated network namespace passed local jumbo/loss,
vector, native TCP offload/stream, directional/download handoff, TCP lifecycle
and recovery checks. The expanded suite also failed UDP GSO/GRO aggregation and
IPv4 memory-TUN unreachable-error classification; unmodified official f1dd9d4
fails those same two controls on the same device. Those failures are retained,
not labeled a completely passing phone suite. Initial normal-namespace fixture
failures were Android policy-routing limitations; no such rule remains installed.

Core seven-package native race tests, scoped vet and ordinary/native builds
pass locally. Actual Android Vision/REALITY/testpre first-small requests,
fragmented TLS domain routing, UDP443 feedback and bidirectional native FD
checks pass three times. The final Android dependency graph is separately
checked against its fixed core module. Optional latency-study benchmarks are
not part of these correctness results. No battery superiority is claimed.

## Candidate and publication gates

At this record the new APK is not published or installed. The connected phone's
original com.v2ray.ang APK is2.3.15.6, code4000771,32928570 bytes,
SHA25696419d07084afb26c7d1ffabc14e14da8229993786732d2d66087fffa244680a;
its original APK is retained locally for recovery without copying node settings.

Required final acceptance: core hosted CI (including canonical formatting),
both-distribution unit/compile/assembly/lint, four ABI/ten signed APKs, API24/35
smoke, signatures and embedded native pin verification, and actual phone tests
of the separate audit package. The audit uses controlled SOCKS/DNS fixtures,
shell-UID-only VPN traffic and no user nodes. It covers local UDP/TCP DNS,
configuration reload with distinct answers, FakeDNS reverse mapping and restart/
stop cleanup in addition to backend/lifecycle/bidirectional transfer controls.
A formal release is permitted only after these gates pass; source build,
audit installation, normal app installation and public release are distinct.

The user's explicit exception allows this upstream merge to remove the three
old UI instruction files from tracked history. Their local contents are retained;
no local instruction text is added to the product commit.

## Final candidate corrections

The final immutable dependency inputs supersede the first candidate pins above:
core `4ebac5ac2f8442ff354e02b8c32afdd729d757ff`, Sing
`0b08edba31ccb46e7751283104fcab2b7e2c550b`. The latter restores upstream's
MemoryIO software TCP segmentation if capabilities are revoked after frame
selection; the plain-TUN producer guard remains. Eight actual MemoryIO cases
pass three Go1.27.4 race repetitions and fail the old-guard negative control.

The first app CI passed277 tests per distribution, compilation, assembly and
instrumentation compilation, then failed lint on16 missing Portuguese resources
from upstream. All16 required entries were added. A later F-Droid run exposed a
real per-app query/list interleaving: the new list could pair with an old empty
query. The final source captures both in one main-thread snapshot and computes
filters on Default, rejects older results, orders captured bulk actions and lets
new single-item selections cancel pending bulk work. Deterministic reverse-order
and bulk-action regressions retain the original failing assertion.

The concurrent geo progress display now tracks stable asset GUIDs rather than a
joined display name. JVM and isolated UI checks cover two simultaneous progress
rows, reorder and2-to1-to0 completion. Isolated UI acceptance also covers mobile
and TV backend settings, touch/keyboard/D-pad, testpre save/reopen/recreation and
IME visibility. TalkBack speech and complete accessibility focus order require
separate observation; automated node checks alone do not certify speech output.

The connected device's final Android module graph has passed three complete
standalone protocol repetitions with the same Go1.27.4 toolchain as Actions.
An earlier Go1.27.3 attempt had one test-node bind rejected with EPERM; a standard
library-only rebind control reproduces4/1000 EPERM results on that phone, and a
separate10-repeat REALITY/testpre control passes. No protocol failure is hidden
by that fixture attribution. New dependency CI and final APK acceptance remain
required; later dated publication evidence supersedes candidate-only status.
