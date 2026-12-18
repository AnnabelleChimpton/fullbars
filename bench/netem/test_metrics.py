"""Run with python3 -m unittest discover -s bench/netem."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import report
import verify


class ReceiverMetricsTest(unittest.TestCase):
    def verify_run(self, files):
        with tempfile.TemporaryDirectory() as directory, contextlib.redirect_stdout(io.StringIO()):
            out = Path(directory)
            for name, contents in files.items():
                (out / name).write_text(contents)
            verify.main(out)
            return json.loads((out / "result.json").read_text())

    def test_staylive_duplicate_discards_are_not_skips(self):
        counters = (" received 100 (unique 92), reordered but in time 3, resent 9,"
                    " asked for again 2, lost 0, dropped 8")
        first = "SRT session 1 stats:" + counters
        end = "SRT session 1 ended (closed); skipped damaged 0;" + counters.replace("lost 0", "lost 2")
        second = "SRT session 2 stats:" + counters
        result = self.verify_run({"keeper-events.jsonl": end, "sink.log": first + "\n" + second})
        self.assertEqual(2, result["srt_dropped_unrecoverable"])
        self.assertEqual(16, result["srt_discarded"])
        self.assertEqual(18, result["srt_retransmitted"])
        self.assertIsNone(result["retransmit_excess_ratio"])

    def test_failure_span_uses_first_streak_on_disconnected_link(self):
        result = self.verify_run({
            "meta.json": '{"scenario":"kill-one"}',
            "harness-events.jsonl": '{"t":23,"event":"down","link":"up2"}',
            "sender.log": "srtla: link up1 send failure confirmed in 5 ms\n"
                          "srtla: link up2 send failure confirmed in 23 ms\n"
                          "srtla: link up2 send failure confirmed in 800 ms",
        })
        self.assertEqual(23, result["send_failure_span_ms"])

    def test_missing_keeper_counters_are_unknown(self):
        result = self.verify_run({"meta.json": '{"sink":"keeper"}'})
        self.assertIsNone(result["srt_dropped_unrecoverable"])

    def test_empty_receiver_log_is_unknown(self):
        result = self.verify_run({"sink-srt-stats.jsonl": '{"recv":{}}'})
        self.assertIsNone(result["srt_dropped_unrecoverable"])

    def test_stock_receiver_keeps_its_drop_counter(self):
        result = self.verify_run({"sink-srt-stats.jsonl":
                                  '{"recv":{"packetsLost":9,"packetsDropped":3,"packetsRetransmitted":12}}'})
        self.assertEqual(3, result["srt_dropped_unrecoverable"])
        self.assertEqual(0.25, result["retransmit_excess_ratio"])

    def test_old_medians_convert_once(self):
        metrics = {"srt_lost": 0, "srt_dropped_unrecoverable": 502, "retransmit_excess_ratio": 1}
        report.normalize(metrics, True)
        report.normalize(metrics, True)
        self.assertEqual(0, metrics["srt_dropped_unrecoverable"])
        self.assertEqual(502, metrics["srt_discarded"])
        self.assertNotIn("retransmit_excess_ratio", metrics)

    def test_zero_median_shows_the_nonzero_trial(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = []
            for seed, skips in enumerate((0, 258, 0)):
                path = Path(directory) / f"{seed}.json"
                path.write_text(json.dumps({"receiver": "staylive", "srt_lost": skips,
                                            "srt_dropped_unrecoverable": 3000}))
                paths.append(str(path))
            output = io.StringIO()
            with patch("sys.argv", ["report.py", *paths]), contextlib.redirect_stdout(output):
                report.main()
            self.assertIn("| srt_dropped_unrecoverable | 0 | 0–258 |", output.getvalue())
