#!/usr/bin/env python3
"""Local loopback self-test for receiver.py (no hardware): a fake module sends synthetic frames with
loss, reordering and a duplicate; we check the receiver's stats, WAV, the audio it sends back, ping/pong
and the click round-trip estimate.

    python3 test_receiver.py
"""
import math
import os
import socket
import struct
import sys
import tempfile
import threading
import time
import unittest
import wave

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import receiver as rx  # noqa: E402


class FakeModule:
    """Plays the ESP32: sends audio frames, answers pings, collects what the receiver sends."""

    def __init__(self, rx_port, echo_delay=None):
        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.bind(("127.0.0.1", 0))
        self.sock.settimeout(0.1)
        self.dst = ("127.0.0.1", rx_port)
        self.got_audio = []  # (seq, payload)
        self.pings = 0
        self.echo_delay = echo_delay  # seconds: send received audio back as our uplink (far-end echo)
        self.echo_q = []
        self.stop_ev = threading.Event()
        self.t = threading.Thread(target=self._loop, daemon=True)
        self.t.start()

    def _loop(self):
        while not self.stop_ev.is_set():
            try:
                data, addr = self.sock.recvfrom(2048)
            except socket.timeout:
                continue
            p = rx.unpack(data)
            if p is None:
                continue
            ptype, session, seq, ts, payload = p
            if ptype == rx.T_PING:
                self.pings += 1
                self.sock.sendto(rx.pack(rx.T_PONG, session, seq, ts, payload), addr)
            elif ptype == rx.T_AUDIO:
                self.got_audio.append((seq, payload))
                if self.echo_delay is not None:
                    self.echo_q.append((time.monotonic() + self.echo_delay, payload))

    def send(self, session, seq, payload):
        self.sock.sendto(rx.pack(rx.T_AUDIO, session, seq, seq * rx.FRAME_SAMPLES, payload), self.dst)

    def close(self):
        self.stop_ev.set()
        self.t.join(1)
        self.sock.close()


def sine_frame(seq, hz=1000.0, amp=8000):
    return rx.to_pcm([amp * math.sin(2 * math.pi * hz * (seq * 160 + i) / 8000) for i in range(160)])


def zero_crossings(pcm):
    s = rx.samples(pcm)
    return sum(1 for a, b in zip(s, s[1:]) if (a < 0) != (b < 0))


class ReceiverLoopbackTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.logs = []

    def tearDown(self):
        self.tmp.cleanup()

    def make(self, **kw):
        args = dict(port=0, bind="127.0.0.1", outdir=self.tmp.name, report_every=0.5, session_timeout=0.6,
                    ping_every=0.1, log=self.logs.append)
        args.update(kw)
        r = rx.Receiver(**args)
        r.start()
        return r

    def wait_summary(self, r, timeout=5.0):
        end = time.time() + timeout
        while time.time() < end and not r.summaries:
            time.sleep(0.05)
        self.assertTrue(r.summaries, "no session summary; log:\n" + "\n".join(map(str, self.logs)))
        return r.summaries[0]

    def test_loss_reorder_duplicate_wav_tone_ping(self):
        r = self.make(tx="tone")
        m = FakeModule(r.port)
        session = 0x1234ABCD
        order = [s for s in range(200) if s not in (10, 50, 51, 52)]
        i = order.index(100)
        order[i], order[i + 1] = order[i + 1], order[i]  # 101 arrives before 100
        order.insert(order.index(150) + 1, 150)           # duplicate
        for seq in order:
            m.send(session, seq, sine_frame(seq))
            time.sleep(0.004)
        s = self.wait_summary(r)
        time.sleep(0.2)
        r.stop()
        m.close()

        self.assertEqual(s["session"], "1234abcd")
        self.assertEqual(s["expected"], 200)
        self.assertEqual(s["received"], 196)
        self.assertEqual(s["lost"], 4)
        self.assertAlmostEqual(s["loss_pct"], 2.0)
        self.assertEqual(s["duplicates"], 1)
        self.assertEqual(s["reordered"], 1)
        self.assertEqual(s["loss_bursts"], 2)
        self.assertEqual(s["max_burst_frames"], 3)
        self.assertGreater(s["gap_max_ms"], 0)
        self.assertLess(s["peak_dbfs"], -11)  # amp 8000 -> -12.3 dBFS

        # WAV: all 200 slots, the 4 missing ones filled with silence, frame 100 in place
        with wave.open(s["wav"], "rb") as w:
            self.assertEqual((w.getframerate(), w.getnchannels(), w.getsampwidth()), (8000, 1, 2))
            self.assertEqual(w.getnframes(), 200 * 160)
            pcm = w.readframes(w.getnframes())
        self.assertEqual(s["wav_filled_frames"], 4)
        self.assertEqual(pcm[100 * 320:101 * 320], sine_frame(100))
        self.assertEqual(pcm[10 * 320:11 * 320], b"\x00" * 320)
        self.assertTrue(os.path.exists(s["wav"][:-4] + "_summary.txt"))

        # tone back to the module: consecutive seqs, 440 Hz
        self.assertGreater(len(m.got_audio), 10)
        seqs = [q for q, _ in m.got_audio]
        self.assertEqual(seqs, list(range(seqs[0], seqs[0] + len(seqs))))
        pcm_back = b"".join(p for _, p in m.got_audio)
        dur = len(pcm_back) / 2 / 8000
        hz = zero_crossings(pcm_back) / 2 / dur
        self.assertAlmostEqual(hz, 440, delta=5)

        # ping/pong
        self.assertGreater(m.pings, 0)
        self.assertGreater(s["pongs"], 0)
        self.assertLess(s["rtt_max_ms"], 200)

    def test_loop_echoes_payload(self):
        r = self.make(tx="loop")
        m = FakeModule(r.port)
        sent = [sine_frame(q, hz=700) for q in range(30)]
        for q, p in enumerate(sent):
            m.send(7, q, p)
            time.sleep(0.005)
        self.wait_summary(r)
        r.stop()
        m.close()
        self.assertEqual([p for _, p in m.got_audio], sent)

    def test_click_round_trip(self):
        delay = 0.15
        r = self.make(tx="click", click_every=0.5)
        m = FakeModule(r.port, echo_delay=delay)
        # the fake module streams uplink in real time; uplink = what it received, delayed (far-end echo)
        t_next = time.monotonic()
        for q in range(150):  # 3 s
            now = time.monotonic()
            payload = b"\x00" * 320
            if m.echo_q and m.echo_q[0][0] <= now:
                payload = m.echo_q.pop(0)[1]
            m.send(9, q, payload)
            t_next += 0.02
            time.sleep(max(0, t_next - time.monotonic()))
        s = self.wait_summary(r)
        r.stop()
        m.close()
        self.assertGreaterEqual(s["click_n"], 3, s)
        # echo path: PC -> fake module (+delay, then waits for its next 20 ms slot) -> PC; the receiver
        # subtracts the 20 ms frame-capture time a real module needs, the fake one sends at once
        self.assertGreater(s["click_rtt_median_ms"], delay * 1000 - 25)
        self.assertLess(s["click_rtt_median_ms"], delay * 1000 + 60)

    def test_bad_packets_and_hello(self):
        r = self.make(tx="none")
        m = FakeModule(r.port)
        m.sock.sendto(b"garbage", m.dst)
        m.sock.sendto(rx.pack(rx.T_AUDIO, 1, 0, 0, b"short"), m.dst)
        m.sock.sendto(rx.pack(rx.T_HELLO, 1, 0, 0, b"robby-spike mode=stream call=0"), m.dst)
        m.sock.sendto(rx.pack(rx.T_LOAD, 0, 0, 0, b"\x55" * 1000), m.dst)
        time.sleep(0.4)
        r.stop()
        m.close()
        self.assertEqual(r.bad_packets, 2)
        self.assertEqual(r.hello, 1)
        self.assertEqual(r.load_pkts, 1)
        self.assertIn("mode=stream", r.last_hello_text)
        self.assertGreater(m.pings, 0)  # peer learned from hello -> pings start


if __name__ == "__main__":
    unittest.main(verbosity=2)
