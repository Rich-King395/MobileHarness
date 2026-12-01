# 📊 Deployment measurement

[简体中文](MEASUREMENT_GUIDE.md) · [Home](../README.en.md)

Configure models and authorized apps in this edition and enable its accessibility service. Use only one MobileHarness service at a time.

## Steps

1. Open **Measure** from the task page.
2. Select a D1–D4 label, encoder and measurement mode. D1–D4 are export grouping labels, not performance tiers.
3. Tap **Arm measurement**, return to the task page and start a task normally.
4. Take over and return if relevant. After the task, reopen the measurement page; use **Finish measurement** to end collection early.
5. Tap **Export JSON** and choose a destination.

Use the default encoder for normal deployment measurements. Change it only for an explicit encoder comparison and record the selection.

## Modes

| Mode | Purpose |
| --- | --- |
| Resources | Process CPU, memory samples and local phase timing during a task |
| Handoff response | Software response from the control request to manual-control grant |
| Idle reference | Goes Home, waits 10 seconds and samples for 30 seconds; leave the phone untouched |
| Recovery preparation resources | Resource usage during return preparation; supports separate Harness ON/OFF trials |

Calibration estimates recorder overhead without model calls. Keep calibration and real-task records separate.

## Interpretation

- **CPU** is app-process CPU time, not whole-device utilization or battery energy.
- **Resident memory** is sampled RSS and the sampled window peak, not allocated bytes or an unsampled absolute peak.
- **Local latency** covers instrumented local phases. Do not count remote-model waiting as local processing; inspect timing gaps and failure status.
- **Takeover response** ends at the software manual-control grant. Human deliberation and physical display presentation are excluded.

Exports contain status, counters and numeric measurements, not screenshots, API keys or service addresses. A model completion statement is not an independent success score.

For comparisons, keep tasks and metric definitions consistent and record network, model, system and thermal conditions. Normalize CPU and local processing by actual GUI attempts; interpret memory per sampling window. Preserve failure and missing-handoff status instead of treating missing values as zero.
