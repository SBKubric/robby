#!/usr/bin/env python3
"""Robby ESP32 HFP spike — PC receiver (Python 3.8+, stdlib only).

Listens for call audio from the ESP32 module over UDP, records it to WAV, measures loss / jitter /
reordering / inter-arrival gaps, sends audio back (440 Hz tone, a WAV file, silence, the received
audio itself, or clicks for an echo round-trip estimate) and pings the module for network RTT.

Packet = 16-byte header (big-endian) + payload:
    magic "RB" | version u8 (1) | type u8 | session u32 | seq u32 | timestamp u32
    type 0 audio: 320 bytes s16le mono 8 kHz = 20 ms, timestamp = sample index (8 kHz)
    type 1 load (dummy flood from the module, counted and discarded)
    type 2 ping (PC -> module), type 3 pong (module echoes the ping payload)
    type 4 hello (module -> PC every 2 s in stream modes, ASCII status)

    python3 receiver.py                      # listen on UDP 40000, send 440 Hz tone back
    python3 receiver.py --tx wav --wav speech_8k.wav
    python3 receiver.py --tx loop            # echo the call audio back (manual round-trip test)
    python3 receiver.py --tx click           # clicks every 2 s, detect their echo in incoming audio

Throwaway spike code. Ctrl+C prints the final summary.
"""
import argparse
import math
import os
import random
import socket
import struct
import sys
import threading
import time
import wave

HDR = struct.Struct(">2sBBIII")
MAGIC = b"RB"
VERSION = 1
T_AUDIO, T_LOAD, T_PING, T_PONG, T_HELLO = 0, 1, 2, 3, 4
RATE = 8000
FRAME_SAMPLES = 160
FRAME_BYTES = FRAME_SAMPLES * 2
FRAME_S = FRAME_SAMPLES / RATE
U32 = 0xFFFFFFFF


def pack(ptype, session, seq, ts, payload=b""):
    return HDR.pack(MAGIC, VERSION, ptype, session & U32, seq & U32, ts & U32) + payload


def unpack(data):
    """Return (type, session, seq, ts, payload) or None for a malformed packet."""
    if len(data) < HDR.size:
        return None
    magic, ver, ptype, session, seq, ts = HDR.unpack_from(data)
    if magic != MAGIC or ver != VERSION:
        return None
    return ptype, session, seq, ts, data[HDR.size:]


def samples(pcm):
    n = len(pcm) // 2
    return struct.unpack("<%dh" % n, pcm[: n * 2])


def to_pcm(vals):
    return struct.pack("<%dh" % len(vals), *[max(-32768, min(32767, int(v))) for v in vals])


def dbfs(x):
    return 20 * math.log10(x / 32768.0) if x > 0 else -120.0


def percentile(sorted_vals, p):
    if not sorted_vals:
        return 0.0
    k = (len(sorted_vals) - 1) * p / 100.0
    f = math.floor(k)
    c = min(f + 1, len(sorted_vals) - 1)
    return sorted_vals[f] + (sorted_vals[c] - sorted_vals[f]) * (k - f)


class SessionStats:
    """Per-session stream statistics (one session = one SCO connection on the module)."""

    def __init__(self, session, now):
        self.session = session
        self.t_first = now
        self.t_last = now
        self.received = 0
        self.dups = 0
        self.reordered = 0
        self.first_seq = None
        self.max_seq = None
        self.seen = set()
        self.jitter = 0.0  # RFC 3550 interarrival jitter, in samples
        self._prev_transit = None
        self._prev_arrival = None
        self.gaps_ms = []
        self.sq_sum = 0.0
        self.n_samples = 0
        self.peak = 0
        self.silent_frames = 0

    def add(self, seq, ts, arrival, pcm=None):
        """Account one audio packet. Returns False for a duplicate."""
        if seq in self.seen:
            self.dups += 1
            return False
        self.seen.add(seq)
        self.received += 1
        if self.first_seq is None:
            self.first_seq = self.max_seq = seq
        elif seq < self.max_seq:
            self.reordered += 1
            self.first_seq = min(self.first_seq, seq)
        else:
            self.max_seq = seq
        transit = arrival * RATE - ts
        if self._prev_transit is not None:
            d = abs(transit - self._prev_transit)
            self.jitter += (d - self.jitter) / 16.0
        self._prev_transit = transit
        if self._prev_arrival is not None:
            self.gaps_ms.append((arrival - self._prev_arrival) * 1000.0)
        self._prev_arrival = arrival
        self.t_last = arrival
        if pcm:
            vals = samples(pcm)
            sq = sum(v * v for v in vals)
            self.sq_sum += sq
            self.n_samples += len(vals)
            pk = max(abs(v) for v in vals)
            self.peak = max(self.peak, pk)
            if pk < 64:
                self.silent_frames += 1
        return True

    def summary(self):
        expected = (self.max_seq - self.first_seq + 1) if self.first_seq is not None else 0
        lost = expected - self.received
        bursts, max_burst, run = 0, 0, 0
        if self.first_seq is not None:
            for s in range(self.first_seq, self.max_seq + 1):
                if s in self.seen:
                    run = 0
                else:
                    run += 1
                    if run == 1:
                        bursts += 1
                    max_burst = max(max_burst, run)
        g = sorted(self.gaps_ms)
        rms = math.sqrt(self.sq_sum / self.n_samples) if self.n_samples else 0.0
        return {
            "session": "%08x" % self.session,
            "duration_s": round(self.t_last - self.t_first, 2),
            "received": self.received,
            "expected": expected,
            "lost": lost,
            "loss_pct": round(100.0 * lost / expected, 3) if expected else 0.0,
            "duplicates": self.dups,
            "reordered": self.reordered,
            "loss_bursts": bursts,
            "max_burst_frames": max_burst,
            "jitter_ms": round(self.jitter / RATE * 1000.0, 2),
            "gap_p50_ms": round(percentile(g, 50), 1),
            "gap_p95_ms": round(percentile(g, 95), 1),
            "gap_p99_ms": round(percentile(g, 99), 1),
            "gap_max_ms": round(g[-1], 1) if g else 0.0,
            "gaps_over_40ms": sum(1 for x in g if x > 40),
            "gaps_over_60ms": sum(1 for x in g if x > 60),
            "gaps_over_100ms": sum(1 for x in g if x > 100),
            "rms_dbfs": round(dbfs(rms), 1),
            "peak_dbfs": round(dbfs(self.peak), 1),
            "silent_frames_pct": round(100.0 * self.silent_frames / self.received, 1) if self.received else 0.0,
        }


class SeqWavWriter:
    """Writes frames in sequence order with a small hold-back; missing frames become silence."""

    def __init__(self, path, holdback=5):
        self.path = path
        self.holdback = holdback
        self.w = wave.open(path, "wb")
        self.w.setnchannels(1)
        self.w.setsampwidth(2)
        self.w.setframerate(RATE)
        self.pending = {}
        self.next = None
        self.frames = 0
        self.filled = 0
        self.too_late = 0

    def push(self, seq, pcm):
        if self.next is None:
            self.next = seq
        if seq < self.next:
            self.too_late += 1
            return
        self.pending[seq] = pcm
        self._drain(False)

    def _drain(self, force):
        while self.pending:
            if self.next in self.pending:
                self.w.writeframes(self.pending.pop(self.next))
            elif force or max(self.pending) - self.next >= self.holdback:
                self.w.writeframes(b"\x00" * FRAME_BYTES)
                self.filled += 1
            else:
                break
            self.frames += 1
            self.next += 1

    def close(self):
        self._drain(True)
        self.w.close()


class Receiver:
    def __init__(self, port=40000, bind="0.0.0.0", outdir="recordings", tx="tone", wav_path=None, peer=None,
                 tone_hz=440.0, level=0.25, session_timeout=3.0, report_every=5.0, ping_every=1.0,
                 click_every=2.0, tx_always=False, log=print):
        self.log = log
        self.outdir = outdir
        self.tx_mode = tx
        self.session_timeout = session_timeout
        self.report_every = report_every
        self.ping_every = ping_every
        self.click_every = click_every
        self.tx_always = tx_always
        self.level = level
        self.tone_hz = tone_hz
        os.makedirs(outdir, exist_ok=True)

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 20)
        self.sock.bind((bind, port))
        self.sock.settimeout(0.2)
        self.port = self.sock.getsockname()[1]

        self.fixed_peer = peer
        self.peer = peer
        self.lock = threading.Lock()
        self.stop_ev = threading.Event()
        self.threads = []

        self.cur = None          # SessionStats
        self.cur_wav = None      # SeqWavWriter
        self.summaries = []      # finished session summaries (dicts)
        self.last_audio_arrival = 0.0

        self.bad_packets = 0
        self.other_packets = 0
        self.hello = 0
        self.last_hello_text = ""
        self.load_pkts = 0
        self.load_bytes = 0
        self.load_t0 = None
        self.load_t1 = None

        self.tx_session = random.getrandbits(32)
        self.tx_seq = 0
        self.tx_frames = 0
        self.tx_resyncs = 0
        self.pings_sent = 0
        self.rtts_ms = []
        self.click_rtts_ms = []
        self._click_pending = None  # monotonic time of the click's first sample
        self._click_noise = 300.0

        self._tone = None
        self._wav_pcm = None
        self._wav_pos = 0
        if tx == "tone":
            # 440 Hz fits 1 s exactly -> 50 frames loop seamlessly
            n = RATE
            amp = 32767 * level
            self._tone = to_pcm([amp * math.sin(2 * math.pi * tone_hz * i / RATE) for i in range(n)])
        elif tx == "wav":
            self._wav_pcm = self._load_wav(wav_path)

    # ---------------------------------------------------------------- helpers
    @staticmethod
    def _load_wav(path):
        if not path:
            raise SystemExit("--tx wav needs --wav FILE (8 kHz, mono, 16-bit PCM)")
        with wave.open(path, "rb") as w:
            if w.getframerate() != RATE or w.getnchannels() != 1 or w.getsampwidth() != 2:
                raise SystemExit("%s: need 8000 Hz mono 16-bit PCM, got %d Hz %d ch %d bytes/sample.\n"
                                 "Convert e.g.: ffmpeg -i in.wav -ar 8000 -ac 1 -sample_fmt s16 out.wav"
                                 % (path, w.getframerate(), w.getnchannels(), w.getsampwidth()))
            pcm = w.readframes(w.getnframes())
        if len(pcm) % FRAME_BYTES:
            pcm += b"\x00" * (FRAME_BYTES - len(pcm) % FRAME_BYTES)
        if not pcm:
            raise SystemExit("%s: empty WAV" % path)
        return pcm

    def _next_payload(self, now):
        m = self.tx_mode
        if m == "tone":
            off = (self.tx_seq % (RATE // FRAME_SAMPLES)) * FRAME_BYTES
            return self._tone[off:off + FRAME_BYTES]
        if m == "wav":
            p = self._wav_pcm[self._wav_pos:self._wav_pos + FRAME_BYTES]
            self._wav_pos = (self._wav_pos + FRAME_BYTES) % len(self._wav_pcm)
            return p
        if m == "click":
            period = max(1, int(round(self.click_every / FRAME_S)))
            if self.tx_seq % period == 0:
                # 20 ms 1 kHz burst (CVSD keeps tones better than single impulses)
                amp = 32767 * 0.5
                self._click_pending = now
                return to_pcm([amp * math.sin(2 * math.pi * 1000 * i / RATE) for i in range(FRAME_SAMPLES)])
            return b"\x00" * FRAME_BYTES
        return b"\x00" * FRAME_BYTES  # silence

    def _send_audio(self, payload):
        peer = self.peer
        if peer is None:
            return
        pkt = pack(T_AUDIO, self.tx_session, self.tx_seq, self.tx_seq * FRAME_SAMPLES, payload)
        self.tx_seq += 1
        try:
            self.sock.sendto(pkt, peer)
            self.tx_frames += 1
        except OSError:
            pass

    def _end_session(self, reason):
        if self.cur is None:
            return
        s = self.cur.summary()
        s["end_reason"] = reason
        if self.cur_wav:
            self.cur_wav.close()
            s["wav"] = self.cur_wav.path
            s["wav_frames"] = self.cur_wav.frames
            s["wav_filled_frames"] = self.cur_wav.filled
        s.update(self._side_stats())
        self.summaries.append(s)
        text = format_summary(s)
        self.log(text)
        if self.cur_wav:
            with open(self.cur_wav.path[:-4] + "_summary.txt", "w") as f:
                f.write(text + "\n")
        self.cur = None
        self.cur_wav = None

    def _side_stats(self):
        r = sorted(self.rtts_ms)
        c = sorted(self.click_rtts_ms)
        d = {
            "tx_mode": self.tx_mode,
            "tx_frames": self.tx_frames,
            "tx_resyncs": self.tx_resyncs,
            "pings_sent": self.pings_sent,
            "pongs": len(r),
            "rtt_min_ms": round(r[0], 1) if r else None,
            "rtt_avg_ms": round(sum(r) / len(r), 1) if r else None,
            "rtt_p95_ms": round(percentile(r, 95), 1) if r else None,
            "rtt_max_ms": round(r[-1], 1) if r else None,
            "click_n": len(c),
            "click_rtt_median_ms": round(percentile(c, 50), 1) if c else None,
            "click_rtt_min_ms": round(c[0], 1) if c else None,
            "click_rtt_max_ms": round(c[-1], 1) if c else None,
            "load_pkts": self.load_pkts,
            "load_kbps": round(self.load_bytes * 8 / 1000.0 / (self.load_t1 - self.load_t0), 1)
            if self.load_t0 is not None and self.load_t1 > self.load_t0 else 0.0,
            "hello": self.hello,
            "bad_packets": self.bad_packets,
        }
        return d

    # ---------------------------------------------------------------- threads
    def _rx_loop(self):
        while not self.stop_ev.is_set():
            try:
                data, addr = self.sock.recvfrom(4096)
            except socket.timeout:
                continue
            except OSError:
                if self.stop_ev.is_set():
                    return
                continue
            now = time.monotonic()
            p = unpack(data)
            if p is None:
                with self.lock:
                    self.bad_packets += 1
                continue
            ptype, session, seq, ts, payload = p
            with self.lock:
                if self.fixed_peer is None and ptype in (T_AUDIO, T_HELLO, T_PONG) and addr != self.peer:
                    self.log("peer: module at %s:%d" % addr)
                    self.peer = addr
                if ptype == T_AUDIO:
                    if len(payload) != FRAME_BYTES:
                        self.bad_packets += 1
                        continue
                    self._on_audio(session, seq, ts, payload, now)
                elif ptype == T_PONG and len(payload) >= 8:
                    sent_ns = struct.unpack(">Q", payload[:8])[0]
                    self.rtts_ms.append((time.monotonic_ns() - sent_ns) / 1e6)
                elif ptype == T_HELLO:
                    self.hello += 1
                    self.last_hello_text = payload.decode("ascii", "replace")
                elif ptype == T_LOAD:
                    self.load_pkts += 1
                    self.load_bytes += len(data)
                    if self.load_t0 is None:
                        self.load_t0 = now
                    self.load_t1 = now
                else:
                    self.other_packets += 1

    def _on_audio(self, session, seq, ts, payload, now):
        if self.cur is None or self.cur.session != session:
            if self.cur is not None:
                self._end_session("new session")
            self.cur = SessionStats(session, now)
            name = "rx_%s_%08x.wav" % (time.strftime("%Y%m%d-%H%M%S"), session)
            self.cur_wav = SeqWavWriter(os.path.join(self.outdir, name))
            self.log("session %08x started, recording %s" % (session, self.cur_wav.path))
        self.last_audio_arrival = now
        if self.cur.add(seq, ts, now, payload):
            self.cur_wav.push(seq, payload)
        if self.tx_mode == "loop":
            self._send_audio(payload)
        elif self.tx_mode == "click":
            self._detect_click(payload, now)

    def _detect_click(self, payload, now):
        vals = samples(payload)
        pk = max(abs(v) for v in vals)
        t0 = self._click_pending
        if t0 is not None and now - t0 > self.click_every * 0.9:
            self._click_pending = t0 = None  # no echo for this click
        thr = max(3000.0, 6 * self._click_noise)
        if t0 is None or now - t0 < 0.005 or pk <= thr:
            self._click_noise = 0.95 * self._click_noise + 0.05 * pk  # noise floor outside detections
            return
        i = next(k for k, v in enumerate(vals) if abs(v) > thr / 2)
        arrival_of_sample = now - (FRAME_SAMPLES - i) / RATE
        self.click_rtts_ms.append((arrival_of_sample - t0) * 1000.0)
        self._click_pending = None

    def _tx_loop(self):
        next_t = time.monotonic()
        last_ping = 0.0
        while not self.stop_ev.is_set():
            now = time.monotonic()
            if now < next_t:
                self.stop_ev.wait(next_t - now)
                continue
            if now - next_t > 0.1:
                next_t = now
                self.tx_resyncs += 1
            next_t += FRAME_S
            with self.lock:
                if self.peer is None:
                    continue
                active = self.tx_always or (self.cur is not None and now - self.last_audio_arrival < 1.0)
                if active and self.tx_mode in ("tone", "wav", "silence", "click"):
                    self._send_audio(self._next_payload(now))
                if self.ping_every and now - last_ping >= self.ping_every:
                    last_ping = now
                    try:
                        self.sock.sendto(pack(T_PING, 0, self.pings_sent, 0, struct.pack(">Q", time.monotonic_ns())),
                                         self.peer)
                        self.pings_sent += 1
                    except OSError:
                        pass

    def _report_loop(self):
        last = time.monotonic()
        prev_rx = prev_tx = 0
        while not self.stop_ev.wait(0.2):
            now = time.monotonic()
            with self.lock:
                if self.cur is not None and now - self.cur.t_last > self.session_timeout:
                    self._end_session("timeout (no audio for %.1f s)" % self.session_timeout)
                if now - last < self.report_every:
                    continue
                span = now - last
                last = now
                if self.cur is None:
                    self.log("waiting: peer=%s hello=%d pongs=%d/%d last_hello='%s'"
                             % ("%s:%d" % self.peer if self.peer else "-", self.hello, len(self.rtts_ms),
                                self.pings_sent, self.last_hello_text))
                    continue
                s = self.cur.summary()
                rx = self.cur.received
                r = self.rtts_ms[-max(1, int(span / max(self.ping_every, 0.01))):] if self.rtts_ms else []
                self.log("rx %+d fr (%.0f fps) lost %d (%.2f%%) reord %d dup %d jitter %.1fms gap p99 %.0fms max %.0fms"
                         " | tx %+d fr | rtt %s | load %d pkts"
                         % (rx - prev_rx, (rx - prev_rx) / span, s["lost"], s["loss_pct"], s["reordered"],
                            s["duplicates"], s["jitter_ms"], s["gap_p99_ms"], s["gap_max_ms"],
                            self.tx_frames - prev_tx,
                            "%.1f/%.1fms" % (sum(r) / len(r), max(r)) if r else "-", self.load_pkts))
                prev_rx, prev_tx = rx, self.tx_frames

    # ---------------------------------------------------------------- control
    def start(self):
        for fn in (self._rx_loop, self._tx_loop, self._report_loop):
            t = threading.Thread(target=fn, daemon=True)
            t.start()
            self.threads.append(t)

    def stop(self):
        self.stop_ev.set()
        for t in self.threads:
            t.join(2)
        with self.lock:
            self._end_session("stopped")
        self.sock.close()


def format_summary(s):
    lines = [
        "==================== SESSION %s SUMMARY ====================" % s["session"],
        "duration %.1f s, end: %s" % (s["duration_s"], s.get("end_reason", "-")),
        "frames received %d / expected %d, lost %d (%.3f%%), duplicates %d, reordered %d"
        % (s["received"], s["expected"], s["lost"], s["loss_pct"], s["duplicates"], s["reordered"]),
        "loss bursts %d, longest %d frames (%d ms)" % (s["loss_bursts"], s["max_burst_frames"],
                                                     s["max_burst_frames"] * 20),
        "jitter (RFC 3550) %.2f ms; inter-arrival p50 %.1f / p95 %.1f / p99 %.1f / max %.1f ms; "
        "gaps >40ms %d, >60ms %d, >100ms %d"
        % (s["jitter_ms"], s["gap_p50_ms"], s["gap_p95_ms"], s["gap_p99_ms"], s["gap_max_ms"],
           s["gaps_over_40ms"], s["gaps_over_60ms"], s["gaps_over_100ms"]),
        "audio level rms %.1f dBFS, peak %.1f dBFS, silent frames %.1f%%"
        % (s["rms_dbfs"], s["peak_dbfs"], s["silent_frames_pct"]),
    ]
    if "wav" in s:
        lines.append("WAV %s (%d frames, %d filled with silence)" % (s["wav"], s["wav_frames"], s["wav_filled_frames"]))
    lines.append("sent to module: %d frames (%s), scheduler resyncs %d" % (s["tx_frames"], s["tx_mode"], s["tx_resyncs"]))
    if s["pongs"]:
        lines.append("network RTT PC<->module (ping): n=%d/%d min %.1f avg %.1f p95 %.1f max %.1f ms"
                     % (s["pongs"], s["pings_sent"], s["rtt_min_ms"], s["rtt_avg_ms"], s["rtt_p95_ms"], s["rtt_max_ms"]))
    else:
        lines.append("network RTT: no pongs (%d pings sent)" % s["pings_sent"])
    if s["tx_mode"] == "click":
        if s["click_n"]:
            lines.append("click echo round-trip: n=%d median %.0f ms (min %.0f, max %.0f)"
                         % (s["click_n"], s["click_rtt_median_ms"], s["click_rtt_min_ms"], s["click_rtt_max_ms"]))
        else:
            lines.append("click echo round-trip: no echo detected")
    if s["load_pkts"]:
        lines.append("dummy flood from module: %d packets, ~%.0f kbit/s" % (s["load_pkts"], s["load_kbps"]))
    lines.append("bad packets %d, hello %d" % (s["bad_packets"], s["hello"]))
    lines.append("=" * 61)
    return "\n".join(lines)


def parse_peer(text):
    if not text:
        return None
    host, _, port = text.partition(":")
    return (host, int(port) if port else 40000)


def main(argv=None):
    ap = argparse.ArgumentParser(description="Robby ESP32 HFP spike: UDP call-audio receiver")
    ap.add_argument("--port", type=int, default=40000, help="UDP port to listen on (default 40000)")
    ap.add_argument("--bind", default="0.0.0.0", help="address to bind (default all interfaces)")
    ap.add_argument("--out", default="recordings", help="directory for WAV files and summaries")
    ap.add_argument("--tx", choices=["tone", "wav", "silence", "loop", "click", "none"], default="tone",
                    help="what to send to the module: tone (440 Hz), wav, silence, loop (echo call audio back), "
                         "click (1 kHz burst every --click-every s and echo detection), none")
    ap.add_argument("--wav", help="8 kHz mono 16-bit WAV for --tx wav (looped)")
    ap.add_argument("--tone-hz", type=float, default=440.0)
    ap.add_argument("--level", type=float, default=0.25, help="tone amplitude 0..1 (default 0.25 = -12 dBFS)")
    ap.add_argument("--peer", help="module IP[:port] if you want to send before it talks (default: learn)")
    ap.add_argument("--tx-always", action="store_true", help="send audio even when no call audio arrives")
    ap.add_argument("--report", type=float, default=5.0, help="seconds between progress lines")
    ap.add_argument("--session-timeout", type=float, default=3.0, help="end a session after this silence (s)")
    ap.add_argument("--ping-every", type=float, default=1.0, help="ping interval s (0 = off)")
    ap.add_argument("--click-every", type=float, default=2.0)
    ap.add_argument("--duration", type=float, default=0, help="exit after N seconds (0 = until Ctrl+C)")
    a = ap.parse_args(argv)

    def log(msg):
        print("[%s] %s" % (time.strftime("%H:%M:%S"), msg), flush=True)

    r = Receiver(port=a.port, bind=a.bind, outdir=a.out, tx=a.tx, wav_path=a.wav, peer=parse_peer(a.peer),
                 tone_hz=a.tone_hz, level=a.level, session_timeout=a.session_timeout, report_every=a.report,
                 ping_every=a.ping_every, click_every=a.click_every, tx_always=a.tx_always, log=log)
    log("listening on UDP %s:%d, tx=%s, recordings in %s" % (a.bind, r.port, a.tx, os.path.abspath(a.out)))
    log("on the module: target <this PC's IP> %d" % r.port)
    r.start()
    try:
        if a.duration:
            time.sleep(a.duration)
        else:
            while True:
                time.sleep(3600)
    except KeyboardInterrupt:
        pass
    r.stop()
    if not r.summaries:
        log("no audio received")
    return 0


if __name__ == "__main__":
    sys.exit(main())
