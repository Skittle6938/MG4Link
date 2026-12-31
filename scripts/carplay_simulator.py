#!/usr/bin/env python3
"""PC iPhone CarPlay simulator for end-to-end testing of MG4Play without an iPhone.

Drives the full CarPlay AirPlay protocol directly against MG4Play (port 7001):
  1. HomeKit /pair-setup (SRP-6a 3072-bit SHA-512, PIN "3939", Ed25519 key exchange)
  2. HomeKit /pair-verify (X25519 + Ed25519 -> ChaCha20-Poly1305 control cipher)
  3. Hardware Apple MFi 3.0 /auth-setup (verifies genuine MG4 ECDSA P-256 signature)
  4. GET /info (validates displays, HID devices, audio formats)
  5. SETUP control + encrypted event channel (receives live MG4 touchscreen HID events)
  6. SETUP screen (type 110) + audio (type 100 LPCM 48 kHz stereo, SAIC DSP bus 50)
  7. RECORD + animated 1280x720 H.264 Baseline zero-reorder test video + chime audio

Usage:
  Over MG4 Wi-Fi (tests video + audio + touch):
    py scripts/carplay_simulator.py --host 192.168.43.1 --port 7001

  Over ADB USB/TCP (auto-forwards TCP ports; tests MFi + video + touch):
    py scripts/carplay_simulator.py --adb --port 7001
"""
from __future__ import annotations

import argparse
import hashlib
import math
import os
import plistlib
import socket
import struct
import subprocess
import sys
import threading
import time
from typing import Dict, List, Optional, Tuple

from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec, ed25519, utils, x25519
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF
from cryptography.hazmat.primitives.serialization import pkcs7

# RFC 5054 3072-bit prime (matches Srp6a.kt)
SRP_N_HEX = (
    "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74"
    "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437"
    "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED"
    "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05"
    "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB"
    "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B"
    "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183"
    "995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A"
    "85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7AB"
    "F5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864D8"
    "7602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208"
    "E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
)
SRP_N = int(SRP_N_HEX, 16)
SRP_G = 5
SRP_N_BYTES = 384


def int_to_bytes_min(v: int) -> bytes:
    if v == 0:
        return b"\x00"
    return v.to_bytes((v.bit_length() + 7) // 8, "big")


def int_to_bytes_pad(v: int, length: int = SRP_N_BYTES) -> bytes:
    raw = int_to_bytes_min(v)
    return raw.rjust(length, b"\x00")


def sha512(*parts: bytes) -> bytes:
    h = hashlib.sha512()
    for p in parts:
        h.update(p)
    return h.digest()


def hkdf_sha512(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    return HKDF(algorithm=hashes.SHA512(), length=length, salt=salt, info=info).derive(ikm)


def nonce64(counter: int) -> bytes:
    return b"\x00\x00\x00\x00" + struct.pack("<Q", counter)


def nonce_label(label: str) -> bytes:
    raw = label.encode("ascii")[:8].ljust(8, b"\x00")
    return b"\x00\x00\x00\x00" + raw


def tlv8_encode(items: List[Tuple[int, bytes]]) -> bytes:
    out = bytearray()
    for tag, value in items:
        if not value:
            out.append(tag & 0xFF)
            out.append(0)
            continue
        offset = 0
        while offset < len(value):
            chunk = value[offset : offset + 255]
            out.append(tag & 0xFF)
            out.append(len(chunk))
            out.extend(chunk)
            offset += len(chunk)
    return bytes(out)


def tlv8_decode(data: bytes) -> Dict[int, bytes]:
    out: Dict[int, bytearray] = {}
    i = 0
    while i + 2 <= len(data):
        tag = data[i]
        length = data[i + 1]
        i += 2
        chunk = data[i : i + length]
        i += length
        out.setdefault(tag, bytearray()).extend(chunk)
    return {k: bytes(v) for k, v in out.items()}


class ControlCipher:
    def __init__(self, read_key: bytes, write_key: bytes) -> None:
        self._r_aead = ChaCha20Poly1305(read_key)
        self._w_aead = ChaCha20Poly1305(write_key)
        self._r_cnt = 0
        self._w_cnt = 0
        self._buf = bytearray()

    def encrypt(self, plaintext: bytes) -> bytes:
        out = bytearray()
        off = 0
        while True:
            chunk = plaintext[off : off + 0x4000]
            hdr = struct.pack("<H", len(chunk))
            sealed = self._w_aead.encrypt(nonce64(self._w_cnt), chunk, hdr)
            self._w_cnt += 1
            out.extend(hdr)
            out.extend(sealed)
            off += 0x4000
            if off >= len(plaintext):
                break
        return bytes(out)

    def feed_decrypt(self, data: bytes) -> bytes:
        self._buf.extend(data)
        out = bytearray()
        while len(self._buf) >= 2:
            length = struct.unpack_from("<H", self._buf, 0)[0]
            end = 2 + length + 16
            if len(self._buf) < end:
                break
            hdr = bytes(self._buf[:2])
            ct = bytes(self._buf[2:end])
            del self._buf[:end]
            out.extend(self._r_aead.decrypt(nonce64(self._r_cnt), ct, hdr))
            self._r_cnt += 1
        return bytes(out)


# ── Pure-Python H.264 Baseline (profile_idc=66, num_reorder_frames=0) generator ──

class BitWriter:
    def __init__(self) -> None:
        self._bits: List[int] = []

    def u(self, val: int, n: int) -> None:
        for shift in range(n - 1, -1, -1):
            self._bits.append((val >> shift) & 1)

    def bits_str(self, s: str) -> None:
        for ch in s:
            self._bits.append(1 if ch == "1" else 0)

    def ue(self, val: int) -> None:
        v = val + 1
        n = v.bit_length() - 1
        self.u(0, n)
        self.u(v, n + 1)

    def se(self, val: int) -> None:
        if val <= 0:
            self.ue(-2 * val)
        else:
            self.ue(2 * val - 1)

    def align_zero(self) -> None:
        rem = len(self._bits) % 8
        if rem:
            self.u(0, 8 - rem)

    def rbsp_trailing_bits(self) -> None:
        self.u(1, 1)
        self.align_zero()

    def to_nal(self, nal_header: int) -> bytes:
        raw = bytearray()
        for i in range(0, len(self._bits), 8):
            b = 0
            for j in range(8):
                b = (b << 1) | (self._bits[i + j] if i + j < len(self._bits) else 0)
            raw.append(b)
        # Insert H.264 emulation-prevention bytes (00 00 00..03 -> 00 00 03 xx).
        out = bytearray([nal_header])
        zeros = 0
        for byte in raw:
            if zeros >= 2 and byte <= 3:
                out.append(3)
                zeros = 0
            out.append(byte)
            zeros = zeros + 1 if byte == 0 else 0
        return bytes(out)


class H264TestPatternGenerator:
    """Generates valid ITU-T H.264 Baseline (profile_idc=66, zero reorder) 1280x720 IDR frames.

    Uses I_PCM seed macroblocks for color bar transitions & animated/touch blocks, and
    I_16x16 horizontal/vertical zero-residual macroblocks everywhere else (~7 KB per 720p IDR).
    """

    # SMPTE-style Y, Cb, Cr palette (8 vertical bars)
    BARS = [
        (235, 128, 128),  # White
        (210, 16, 146),   # Yellow
        (170, 166, 16),   # Cyan
        (145, 54, 34),    # Green
        (106, 202, 222),  # Magenta
        (81, 90, 240),    # Red
        (41, 240, 110),   # Blue
        (24, 128, 128),   # Dark charcoal
    ]

    def __init__(self, width: int = 1280, height: int = 720) -> None:
        self.width = (width + 15) & ~15
        self.height = (height + 15) & ~15
        self.mb_w = self.width // 16
        self.mb_h = self.height // 16
        self.sps = self._build_sps()
        self.pps = self._build_pps()

    def _build_sps(self) -> bytes:
        bw = BitWriter()
        bw.u(66, 8)          # profile_idc = 66 (Baseline)
        bw.u(0xC0, 8)        # constraint_set0=1, constraint_set1=1
        bw.u(40, 8)          # level_idc = 4.0 (supports full 1920x720 / 1920x1080)
        bw.ue(0)             # seq_parameter_set_id
        bw.ue(0)             # log2_max_frame_num_minus4 (=4)
        bw.ue(2)             # pic_order_cnt_type = 2 (zero reorder!)
        bw.ue(1)             # max_num_ref_frames = 1
        bw.u(0, 1)           # gaps_in_frame_num_value_allowed_flag
        bw.ue(self.mb_w - 1)
        bw.ue(self.mb_h - 1)
        bw.u(1, 1)           # frame_mbs_only_flag = 1
        bw.u(0, 1)           # direct_8x8_inference_flag
        bw.u(0, 1)           # frame_cropping_flag
        # VUI with explicit bitstream_restriction: max_num_reorder_frames = 0
        bw.u(1, 1)           # vui_parameters_present_flag
        bw.u(0, 1)           # aspect_ratio_info_present_flag
        bw.u(0, 1)           # overscan_info_present_flag
        bw.u(0, 1)           # video_signal_type_present_flag
        bw.u(0, 1)           # chroma_loc_info_present_flag
        bw.u(0, 1)           # timing_info_present_flag
        bw.u(0, 1)           # nal_hrd_parameters_present_flag
        bw.u(0, 1)           # vcl_hrd_parameters_present_flag
        bw.u(0, 1)           # pic_struct_present_flag
        bw.u(1, 1)           # bitstream_restriction_flag
        bw.u(1, 1)           # motion_vectors_over_pic_boundaries_flag
        bw.ue(0)             # max_bytes_per_pic_denom
        bw.ue(0)             # max_bits_per_mb_denom
        bw.ue(10)            # log2_max_mv_length_horizontal
        bw.ue(10)            # log2_max_mv_length_vertical
        bw.ue(0)             # max_num_reorder_frames = 0!
        bw.ue(1)             # max_dec_frame_buffering = 1
        bw.rbsp_trailing_bits()
        return bw.to_nal(0x67)

    def _build_pps(self) -> bytes:
        bw = BitWriter()
        bw.ue(0)             # pic_parameter_set_id
        bw.ue(0)             # seq_parameter_set_id
        bw.u(0, 1)           # entropy_coding_mode_flag = 0 (CAVLC)
        bw.u(0, 1)           # bottom_field_pic_order_in_frame_present_flag
        bw.ue(0)             # num_slice_groups_minus1
        bw.ue(0)             # num_ref_idx_l0_default_active_minus1
        bw.ue(0)             # num_ref_idx_l1_default_active_minus1
        bw.u(0, 1)           # weighted_pred_flag
        bw.u(0, 2)           # weighted_bipred_idc
        bw.se(0)             # pic_init_qp_minus26
        bw.se(0)             # pic_init_qs_minus26
        bw.se(0)             # chroma_qp_index_offset
        bw.u(1, 1)           # deblocking_filter_control_present_flag
        bw.u(0, 1)           # constrained_intra_pred_flag
        bw.u(0, 1)           # redundant_pic_cnt_present_flag
        bw.rbsp_trailing_bits()
        return bw.to_nal(0x68)

    def avcc_config(self) -> bytes:
        """Builds an ISO-BMFF avcC box prefixed with 'avcC' for ScreenStream OP_VIDEO_CONFIG."""
        avcc = (
            bytes([1, self.sps[1], self.sps[2], self.sps[3], 0xFF, 0xE1])
            + struct.pack(">H", len(self.sps))
            + self.sps
            + bytes([1])
            + struct.pack(">H", len(self.pps))
            + self.pps
        )
        # Wrap with 4-byte length + "avcC" fourcc (detected by ScreenCodec.detectConfig)
        return struct.pack(">I", len(avcc) + 8) + b"avcC" + avcc

    @staticmethod
    def _zero_dc_vlc(nc: int) -> str:
        # ITU-T H.264 Table 9-5: TotalCoeff=0, TrailingOnes=0
        if nc < 2:
            return "1"
        if nc < 4:
            return "11"
        if nc < 8:
            return "1111"
        return "000011"

    def encode_idr_avcc(self, frame_idx: int, touch_mb: Optional[Tuple[int, int]] = None) -> bytes:
        """Encodes one complete 1280x720 IDR frame in 4-byte AVCC length-prefixed format."""
        bw = BitWriter()
        # Slice header (IDR, slice_type = 7 = I-slice)
        bw.ue(0)                    # first_mb_in_slice
        bw.ue(7)                    # slice_type = I (all I)
        bw.ue(0)                    # pic_parameter_set_id
        bw.u(0, 4)                  # frame_num (0 for IDR)
        bw.ue(frame_idx & 0xFFFF)   # idr_pic_id
        bw.u(0, 1)                  # no_output_of_prior_pics_flag
        bw.u(0, 1)                  # long_term_reference_flag
        bw.se(0)                    # slice_qp_delta
        bw.ue(1)                    # disable_deblocking_filter_idc = 1

        bar_w = max(1, self.mb_w // len(self.BARS))
        # Animated sliding indicator bar across bottom band (rows mb_h-5..mb_h-3)
        anim_x = (frame_idx * 2) % self.mb_w
        # Track per-MB TotalCoeff (16 for I_PCM, 0 for zero-residual I_16x16) for exact nC!
        tc = [[0] * self.mb_w for _ in range(self.mb_h)]
        # Track exact color rendered into each MB so vertical/horizontal prediction stays crisp
        grid: List[List[Tuple[int, int, int]]] = [[self.BARS[0]] * self.mb_w for _ in range(self.mb_h)]

        for y in range(self.mb_h):
            for x in range(self.mb_w):
                color = self.BARS[min(len(self.BARS) - 1, x // bar_w)]
                # Animated horizontal sweep strip near bottom so motion is unmistakable
                if self.mb_h - 6 <= y <= self.mb_h - 3:
                    dist = (x - anim_x) % self.mb_w
                    if dist < 4:
                        color = (235, 128, 128)  # Bright white moving block
                    else:
                        color = (32, 128, 128)   # Dark track bar
                # Live touch crosshair marker (3x3 bright red/white square!)
                if touch_mb is not None:
                    tx, ty = touch_mb
                    if abs(x - tx) <= 1 and abs(y - ty) <= 1:
                        color = (235, 128, 128) if (x == tx and y == ty) else (81, 90, 240)
                grid[y][x] = color

                can_copy_left = x > 0 and grid[y][x - 1] == color
                can_copy_top = y > 0 and grid[y - 1][x] == color

                if can_copy_top or can_copy_left:
                    # Compute exact nC for Intra16x16DCLevel (H.264 9.2.1)
                    if x > 0 and y > 0:
                        nc = (tc[y][x - 1] + tc[y - 1][x] + 1) >> 1
                    elif x > 0:
                        nc = tc[y][x - 1]
                    else:
                        nc = tc[y - 1][x]

                    if can_copy_top:
                        bw.ue(1)             # mb_type = 1 (I_16x16_0_0_0: Vertical)
                        bw.ue(2)             # intra_chroma_pred_mode = 2 (Vertical)
                    else:
                        bw.ue(2)             # mb_type = 2 (I_16x16_1_0_0: Horizontal)
                        bw.ue(1)             # intra_chroma_pred_mode = 1 (Horizontal)
                    bw.se(0)                 # mb_qp_delta = 0
                    bw.bits_str(self._zero_dc_vlc(nc))  # Intra16x16DCLevel = all zeros
                    tc[y][x] = 0
                else:
                    # Seed new color region cleanly with I_PCM (mb_type = 25)
                    bw.ue(25)
                    bw.align_zero()
                    yv, cb, cr = color
                    for _ in range(256):
                        bw.u(yv, 8)
                    for _ in range(64):
                        bw.u(cb, 8)
                    for _ in range(64):
                        bw.u(cr, 8)
                    tc[y][x] = 16

        bw.rbsp_trailing_bits()
        idr_nal = bw.to_nal(0x65)
        return struct.pack(">I", len(idr_nal)) + idr_nal


# ── AirPlay RTSP Client + MFi 3.0 Verifier + Screen/Audio/Event Simulator ───────

class AdbForwarder:
    def __init__(self, enabled: bool) -> None:
        self.enabled = enabled
        self._forwarded: List[int] = []

    def resolve(self, remote_port: int) -> Tuple[str, int]:
        if not self.enabled:
            raise RuntimeError("AdbForwarder disabled")
        subprocess.run(
            ["adb", "forward", f"tcp:{remote_port}", f"tcp:{remote_port}"],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.PIPE,
        )
        if remote_port not in self._forwarded:
            self._forwarded.append(remote_port)
        return ("127.0.0.1", remote_port)

    def cleanup(self) -> None:
        for port in self._forwarded:
            subprocess.run(
                ["adb", "forward", "--remove", f"tcp:{port}"],
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
            )
        self._forwarded.clear()


class CarPlaySimulator:
    def __init__(
        self,
        host: str,
        port: int,
        use_adb: bool,
        duration_sec: int,
        fps: int,
        send_audio: bool,
        verify_mfi_cert: bool,
        size_override: Optional[Tuple[int, int]] = None,
    ) -> None:
        self.host = host
        self.port = port
        self.forwarder = AdbForwarder(use_adb)
        self.use_adb = use_adb
        self.duration_sec = duration_sec
        self.fps = fps
        self.send_audio = send_audio and not use_adb
        self.verify_mfi_cert = verify_mfi_cert
        self.size_override = size_override

        self.cseq = 0
        self.ctrl_sock: Optional[socket.socket] = None
        self.ctrl_cipher: Optional[ControlCipher] = None
        self.ctrl_rx_buf = bytearray()

        self.lt_priv = ed25519.Ed25519PrivateKey.generate()
        self.lt_pub = self.lt_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        self.controller_id = "sim-iphone-mg4play-0001"
        self.shared_secret: bytes = b""
        self.width = 1280
        self.height = 720
        self.stop_event = threading.Event()
        self.last_touch_mb: Optional[Tuple[int, int]] = None
        self.touch_count = 0

    def _endpoint(self, port: int) -> Tuple[str, int]:
        if self.use_adb:
            return self.forwarder.resolve(port)
        return (self.host, port)

    def _rtsp(
        self,
        method: str,
        path: str,
        content_type: Optional[str] = None,
        body: bytes = b"",
    ) -> Tuple[int, Dict[str, str], bytes]:
        assert self.ctrl_sock is not None
        self.cseq += 1
        lines = [f"{method} {path} RTSP/1.0", f"CSeq: {self.cseq}"]
        if content_type:
            lines.append(f"Content-Type: {content_type}")
        if body:
            lines.append(f"Content-Length: {len(body)}")
        wire = ("\r\n".join(lines) + "\r\n\r\n").encode("ascii") + body
        payload = self.ctrl_cipher.encrypt(wire) if self.ctrl_cipher else wire
        self.ctrl_sock.sendall(payload)

        while True:
            idx = self.ctrl_rx_buf.find(b"\r\n\r\n")
            if idx != -1:
                head = self.ctrl_rx_buf[:idx].decode("ascii", errors="replace").split("\r\n")
                status = int(head[0].split(" ")[1])
                headers: Dict[str, str] = {}
                for h in head[1:]:
                    if ":" in h:
                        k, v = h.split(":", 1)
                        headers[k.strip().lower()] = v.strip()
                clen = int(headers.get("content-length", "0"))
                end = idx + 4 + clen
                if len(self.ctrl_rx_buf) >= end:
                    resp_body = bytes(self.ctrl_rx_buf[idx + 4 : end])
                    del self.ctrl_rx_buf[:end]
                    return status, headers, resp_body
            chunk = self.ctrl_sock.recv(16384)
            if not chunk:
                raise EOFError("Control socket closed by MG4Play")
            if self.ctrl_cipher:
                self.ctrl_rx_buf.extend(self.ctrl_cipher.feed_decrypt(chunk))
            else:
                self.ctrl_rx_buf.extend(chunk)

    def pair_setup(self) -> None:
        print("[1/7] POST /pair-setup (SRP-6a PIN 3939 + Ed25519)...")
        m1 = tlv8_encode([(0x00, b"\x00"), (0x06, b"\x01")])
        st, _, body = self._rtsp("POST", "/pair-setup", "application/pairing+tlv8", m1)
        assert st == 200, f"pair-setup M1 HTTP {st}"
        t2 = tlv8_decode(body)
        assert 0x07 not in t2, f"pair-setup M2 error: {t2}"
        salt = t2[0x02]
        pub_b = int.from_bytes(t2[0x03], "big")

        # Client SRP-6a computation matching Srp6a.kt
        a = int.from_bytes(os.urandom(32), "big")
        pub_a = pow(SRP_G, a, SRP_N)
        pub_a_pad = int_to_bytes_pad(pub_a)
        pub_b_pad = int_to_bytes_pad(pub_b)

        k = int.from_bytes(sha512(int_to_bytes_min(SRP_N), int_to_bytes_pad(SRP_G)), "big")
        u = int.from_bytes(sha512(pub_a_pad, pub_b_pad), "big")
        x = int.from_bytes(sha512(salt, sha512(b"Pair-Setup:3939")), "big")
        base = (pub_b - k * pow(SRP_G, x, SRP_N)) % SRP_N
        s = pow(base, a + u * x, SRP_N)
        session_key = sha512(int_to_bytes_min(s))

        hn = sha512(int_to_bytes_min(SRP_N))
        hg = sha512(int_to_bytes_min(SRP_G))
        hxor = bytes(x1 ^ x2 for x1, x2 in zip(hn, hg))
        client_proof = sha512(hxor, sha512(b"Pair-Setup"), salt, pub_a_pad, pub_b_pad, session_key)

        m3 = tlv8_encode([(0x06, b"\x03"), (0x03, pub_a_pad), (0x04, client_proof)])
        st, _, body = self._rtsp("POST", "/pair-setup", "application/pairing+tlv8", m3)
        assert st == 200, f"pair-setup M3 HTTP {st}"
        t4 = tlv8_decode(body)
        assert 0x07 not in t4, f"pair-setup M4 error: {t4}"
        expected_m2 = sha512(pub_a_pad, client_proof, session_key)
        assert t4[0x04] == expected_m2, "SRP server proof mismatch!"

        enc_key = hkdf_sha512(session_key, b"Pair-Setup-Encrypt-Salt", b"Pair-Setup-Encrypt-Info")
        sign_key = hkdf_sha512(
            session_key, b"Pair-Setup-Controller-Sign-Salt", b"Pair-Setup-Controller-Sign-Info"
        )
        cid = self.controller_id.encode("utf-8")
        sig = self.lt_priv.sign(sign_key + cid + self.lt_pub)
        sub = tlv8_encode([(0x01, cid), (0x03, self.lt_pub), (0x0A, sig)])
        sealed = ChaCha20Poly1305(enc_key).encrypt(nonce_label("PS-Msg05"), sub, b"")

        m5 = tlv8_encode([(0x06, b"\x05"), (0x05, sealed)])
        st, _, body = self._rtsp("POST", "/pair-setup", "application/pairing+tlv8", m5)
        assert st == 200, f"pair-setup M5 HTTP {st}"
        t6 = tlv8_decode(body)
        assert 0x07 not in t6, f"pair-setup M6 error: {t6}"
        sub6 = tlv8_decode(ChaCha20Poly1305(enc_key).decrypt(nonce_label("PS-Msg06"), t6[0x05], b""))
        print(f"      OK — paired with accessory id={sub6[0x01].decode('utf-8', 'replace')}")

    def pair_verify(self) -> None:
        print("[2/7] POST /pair-verify (X25519 + Ed25519 -> ChaCha20-Poly1305)...")
        eph_priv = x25519.X25519PrivateKey.generate()
        eph_pub = eph_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        m1 = tlv8_encode([(0x06, b"\x01"), (0x03, eph_pub)])
        st, _, body = self._rtsp("POST", "/pair-verify", "application/pairing+tlv8", m1)
        assert st == 200, f"pair-verify M1 HTTP {st}"
        t2 = tlv8_decode(body)
        assert 0x07 not in t2, f"pair-verify M2 error: {t2}"
        acc_eph_pub = t2[0x03]
        self.shared_secret = eph_priv.exchange(x25519.X25519PublicKey.from_public_bytes(acc_eph_pub))
        verify_key = hkdf_sha512(
            self.shared_secret, b"Pair-Verify-Encrypt-Salt", b"Pair-Verify-Encrypt-Info"
        )
        _ = tlv8_decode(ChaCha20Poly1305(verify_key).decrypt(nonce_label("PV-Msg02"), t2[0x05], b""))

        cid = self.controller_id.encode("utf-8")
        sig = self.lt_priv.sign(eph_pub + cid + acc_eph_pub)
        sub3 = tlv8_encode([(0x01, cid), (0x0A, sig)])
        sealed3 = ChaCha20Poly1305(verify_key).encrypt(nonce_label("PV-Msg03"), sub3, b"")
        m3 = tlv8_encode([(0x06, b"\x03"), (0x05, sealed3)])
        st, _, body = self._rtsp("POST", "/pair-verify", "application/pairing+tlv8", m3)
        assert st == 200, f"pair-verify M3 HTTP {st}"
        t4 = tlv8_decode(body)
        assert 0x07 not in t4, f"pair-verify M4 error: {t4}"

        # Server reads with Control-Write-Encryption-Key and writes with Control-Read-Encryption-Key.
        client_write_key = hkdf_sha512(self.shared_secret, b"Control-Salt", b"Control-Write-Encryption-Key")
        client_read_key = hkdf_sha512(self.shared_secret, b"Control-Salt", b"Control-Read-Encryption-Key")
        self.ctrl_cipher = ControlCipher(read_key=client_read_key, write_key=client_write_key)
        print("      OK — control channel encrypted with ChaCha20-Poly1305")

    def auth_setup_mfi(self) -> None:
        print("[3/7] POST /auth-setup (Hardware Apple MFi 3.0 ECDSA verification)...")
        eph_priv = x25519.X25519PrivateKey.generate()
        eph_pub = eph_priv.public_key().public_bytes(
            serialization.Encoding.Raw, serialization.PublicFormat.Raw
        )
        t0 = time.monotonic()
        st, _, body = self._rtsp("POST", "/auth-setup", "application/octet-stream", b"\x01" + eph_pub)
        elapsed_ms = int((time.monotonic() - t0) * 1000)
        assert st == 200, f"/auth-setup failed HTTP {st}"
        acc_pub = body[:32]
        cert_len = struct.unpack_from(">I", body, 32)[0]
        cert_der = body[36 : 36 + cert_len]
        sig_len = struct.unpack_from(">I", body, 36 + cert_len)[0]
        enc_sig = body[40 + cert_len : 40 + cert_len + sig_len]

        shared = eph_priv.exchange(x25519.X25519PublicKey.from_public_bytes(acc_pub))
        aes_key = hashlib.sha1(b"AES-KEY" + shared).digest()[:16]
        aes_iv = hashlib.sha1(b"AES-IV" + shared).digest()[:16]
        dec = Cipher(algorithms.AES(aes_key), modes.CTR(aes_iv)).decryptor()
        raw_sig = dec.update(enc_sig) + dec.finalize()

        if self.verify_mfi_cert:
            pub_key = self._extract_mfi_public_key(cert_der)
            if isinstance(pub_key, ec.EllipticCurvePublicKey) and len(raw_sig) == 64:
                r = int.from_bytes(raw_sig[:32], "big")
                s = int.from_bytes(raw_sig[32:], "big")
                der_sig = utils.encode_dss_signature(r, s)
                pub_key.verify(der_sig, acc_pub + eph_pub, ec.ECDSA(hashes.SHA256()))
                print(
                    f"      PASS — MFi 3.0 ECDSA-P256 signature VERIFIED! "
                    f"(cert={cert_len} B, sig={sig_len} B, {elapsed_ms} ms)"
                )
            else:
                print(f"      WARN — non-EC cert/sig (cert={cert_len} B, sig={sig_len} B, {elapsed_ms} ms)")
        else:
            print(f"      OK — received cert={cert_len} B, sig={sig_len} B in {elapsed_ms} ms")

    @staticmethod
    def _extract_mfi_public_key(cert_der: bytes):
        try:
            return x509.load_der_x509_certificate(cert_der).public_key()
        except ValueError:
            pass
        try:
            certs = pkcs7.load_der_pkcs7_certificates(cert_der)
            if certs:
                return certs[0].public_key()
        except ValueError:
            pass
        # Apple MFi 3.0 chips embed a standard prime256v1 SubjectPublicKeyInfo (91 bytes).
        p256_spki_prefix = bytes.fromhex(
            "3059301306072a8648ce3d020106082a8648ce3d03010703420004"
        )
        idx = cert_der.find(p256_spki_prefix)
        if idx != -1 and idx + 91 <= len(cert_der):
            return serialization.load_der_public_key(cert_der[idx : idx + 91])
        raise ValueError("Could not extract public key from MFi certificate")

    def get_info(self) -> None:
        print("[4/7] GET /info...")
        st, _, body = self._rtsp("GET", "/info")
        assert st == 200, f"/info HTTP {st}"
        info = plistlib.loads(body)
        displays = info.get("displays", [])
        if displays:
            self.width = int(displays[0].get("widthPixels", 1280))
            self.height = int(displays[0].get("heightPixels", 720))
        if self.size_override is not None:
            self.width, self.height = self.size_override
        hid_names = [h.get("name", "?") for h in info.get("hidDevices", [])]
        phys = ""
        if displays:
            phys = f" ({displays[0].get('widthPhysical')}x{displays[0].get('heightPhysical')}mm)"
        print(
            f"      OK — model={info.get('model')} {self.width}x{self.height}{phys} "
            f"HID={hid_names} audioFormats={len(info.get('audioFormats', []))}"
        )

    def _start_event_reader(self, event_port: int) -> None:
        ev_host, ev_port = self._endpoint(event_port)
        sock = socket.create_connection((ev_host, ev_port), timeout=5.0)
        sock.settimeout(0.5)
        # Server encrypts outbound commands with Events-Write-Encryption-Key, reads with Events-Read.
        ev_read_key = hkdf_sha512(self.shared_secret, b"Events-Salt", b"Events-Write-Encryption-Key")
        ev_write_key = hkdf_sha512(self.shared_secret, b"Events-Salt", b"Events-Read-Encryption-Key")
        ev_cipher = ControlCipher(read_key=ev_read_key, write_key=ev_write_key)

        def loop() -> None:
            buf = bytearray()
            mb_w = max(1, ((self.width + 15) & ~15) // 16)
            mb_h = max(1, ((self.height + 15) & ~15) // 16)
            try:
                while not self.stop_event.is_set():
                    try:
                        chunk = sock.recv(8192)
                    except socket.timeout:
                        continue
                    if not chunk:
                        break
                    buf.extend(ev_cipher.feed_decrypt(chunk))
                    while True:
                        idx = buf.find(b"\r\n\r\n")
                        if idx == -1:
                            break
                        head = buf[:idx].decode("ascii", errors="replace").split("\r\n")
                        headers: Dict[str, str] = {}
                        for h in head[1:]:
                            if ":" in h:
                                k, v = h.split(":", 1)
                                headers[k.strip().lower()] = v.strip()
                        clen = int(headers.get("content-length", "0"))
                        end = idx + 4 + clen
                        if len(buf) < end:
                            break
                        body = bytes(buf[idx + 4 : end])
                        del buf[:end]
                        if body:
                            cmd = plistlib.loads(body)
                            ctype = cmd.get("type", "")
                            if ctype == "hidSendReport" and cmd.get("uuid") == "2a2a2a2a":
                                rep = cmd.get("hidReport", b"")
                                if len(rep) >= 6:
                                    down = rep[1] != 0
                                    tx = struct.unpack_from("<H", rep, 2)[0]
                                    ty = struct.unpack_from("<H", rep, 4)[0]
                                    self.touch_count += 1
                                    if down:
                                        mx = min(mb_w - 1, max(0, tx // 16))
                                        my = min(mb_h - 1, max(0, ty // 16))
                                        self.last_touch_mb = (mx, my)
                                    print(f"      [TOUCH #{self.touch_count}] x={tx} y={ty} down={down}")
                            else:
                                print(f"      [EVENT] {ctype} params={cmd.get('params')}")
            finally:
                sock.close()

        threading.Thread(target=loop, daemon=True, name="sim-event-rx").start()

    def _start_screen_sender(self, screen_port: int, conn_id: int) -> None:
        sc_host, sc_port = self._endpoint(screen_port)
        sock = socket.create_connection((sc_host, sc_port), timeout=5.0)
        key = hkdf_sha512(
            self.shared_secret,
            f"DataStream-Salt{conn_id}".encode("ascii"),
            b"DataStream-Output-Encryption-Key",
        )
        aead = ChaCha20Poly1305(key)
        gen = H264TestPatternGenerator(self.width, self.height)

        def send_msg(opcode: int, body: bytes, encrypt: bool, counter: int) -> None:
            hdr = bytearray(128)
            struct.pack_into("<I", hdr, 0, len(body) + (16 if encrypt else 0))
            struct.pack_into("<I", hdr, 4, opcode)
            hdr_bytes = bytes(hdr)
            payload = aead.encrypt(nonce64(counter), body, hdr_bytes) if encrypt else body
            sock.sendall(hdr_bytes + payload)

        def loop() -> None:
            try:
                avcc = gen.avcc_config()
                send_msg(opcode=1, body=avcc, encrypt=False, counter=0)
                print(f"      [VIDEO] Sent H.264 avcC ({len(avcc)} B, {gen.width}x{gen.height} Baseline zero-reorder)")
                frame_idx = 0
                interval = 1.0 / max(1, self.fps)
                while not self.stop_event.is_set():
                    t0 = time.monotonic()
                    idr = gen.encode_idr_avcc(frame_idx, self.last_touch_mb)
                    send_msg(opcode=0, body=idr, encrypt=True, counter=frame_idx)
                    if frame_idx == 0:
                        print(f"      [VIDEO] First IDR frame sent ({len(idr)} B)")
                    frame_idx += 1
                    sleep_s = interval - (time.monotonic() - t0)
                    if sleep_s > 0:
                        self.stop_event.wait(sleep_s)
            except Exception as err:
                if not self.stop_event.is_set():
                    print(f"      [VIDEO] stopped: {err}")
            finally:
                sock.close()

        threading.Thread(target=loop, daemon=True, name="sim-video-tx").start()

    def _start_audio_sender(self, audio_port: int, conn_id: int) -> None:
        key = hkdf_sha512(
            self.shared_secret,
            f"DataStream-Salt{conn_id}".encode("ascii"),
            b"DataStream-Output-Encryption-Key",
        )
        aead = ChaCha20Poly1305(key)
        sock = socket.socket(socket.AF_INET6 if ":" in self.host else socket.AF_INET, socket.SOCK_DGRAM)

        def loop() -> None:
            try:
                seq = 0
                sample = 0
                ssrc = 0x12345678
                samples_per_pkt = 352  # 7.33 ms at 48 kHz (1444 B UDP -> zero Wi-Fi IP fragmentation)
                pkt_period = samples_per_pkt / 48000.0
                start_t = time.monotonic()
                # Pre-send 250 ms burst so MG4Play's jitter buffer starts cleanly without underruns
                print(f"      [AUDIO] Streaming real-time encrypted 48 kHz stereo LPCM to {self.host}:{audio_port}")
                while not self.stop_event.is_set():
                    target_t = start_t + (seq * pkt_period) - 0.200
                    wait_s = target_t - time.monotonic()
                    if wait_s > 0.002:
                        self.stop_event.wait(wait_s)
                        if self.stop_event.is_set():
                            break
                    pcm = bytearray(samples_per_pkt * 4)
                    for i in range(samples_per_pkt):
                        s_idx = sample + i
                        t = s_idx / 48000.0
                        # Warm, clean C-major arpeggio chime every 2.5 s with smooth Hanning envelope
                        cycle = t % 2.5
                        if cycle < 0.45:
                            env = 0.5 * (1.0 - math.cos(2.0 * math.pi * cycle / 0.45))
                            sig = (
                                0.6 * math.sin(2.0 * math.pi * 523.25 * t)
                                + 0.4 * math.sin(2.0 * math.pi * 659.25 * t)
                            )
                            val = int(7000 * env * sig)
                        elif 0.50 <= cycle < 1.05:
                            local = cycle - 0.50
                            env = 0.5 * (1.0 - math.cos(2.0 * math.pi * local / 0.55))
                            sig = (
                                0.5 * math.sin(2.0 * math.pi * 523.25 * t)
                                + 0.3 * math.sin(2.0 * math.pi * 659.25 * t)
                                + 0.3 * math.sin(2.0 * math.pi * 783.99 * t)
                            )
                            val = int(7000 * env * sig)
                        else:
                            val = 0
                        # Big-endian signed 16-bit stereo (AirPlay LPCM wire order)
                        struct.pack_into(">hh", pcm, i * 4, val, val)
                    rtp_hdr = struct.pack(">BBHII", 0x80, 0x60, seq & 0xFFFF, sample & 0xFFFFFFFF, ssrc)
                    aad = rtp_hdr[4:12]
                    nonce_tail = struct.pack("<Q", seq)
                    sealed = aead.encrypt(b"\x00\x00\x00\x00" + nonce_tail, bytes(pcm), aad)
                    sock.sendto(rtp_hdr + sealed + nonce_tail, (self.host, audio_port))
                    seq += 1
                    sample += samples_per_pkt
            except Exception as err:
                if not self.stop_event.is_set():
                    print(f"      [AUDIO] stopped: {err}")
            finally:
                sock.close()

        threading.Thread(target=loop, daemon=True, name="sim-audio-tx").start()

    def run(self) -> None:
        try:
            ctrl_host, ctrl_port = self._endpoint(self.port)
            print(f"Connecting to MG4Play at {ctrl_host}:{ctrl_port} (adb={self.use_adb})...")
            self.ctrl_sock = socket.create_connection((ctrl_host, ctrl_port), timeout=5.0)
            self.ctrl_sock.settimeout(10.0)

            self.pair_setup()
            self.pair_verify()
            self.auth_setup_mfi()
            self.get_info()

            print("[5/7] SETUP #1 (session control + event channel)...")
            setup1 = plistlib.dumps(
                {
                    "name": "MG4Play Simulator",
                    "deviceID": "AA:BB:CC:DD:EE:01",
                    "macAddress": "AA:BB:CC:DD:EE:01",
                    "model": "iPhone16,1",
                    "osVersion": "18.0",
                    "sourceVersion": "220.68",
                    "timingPort": 0,
                },
                fmt=plistlib.FMT_BINARY,
            )
            st, _, body = self._rtsp("SETUP", "rtsp://localhost/1", "application/x-apple-binary-plist", setup1)
            assert st == 200, f"SETUP #1 HTTP {st}"
            r1 = plistlib.loads(body)
            event_port = int(r1["eventPort"])
            print(f"      OK — eventPort={event_port} timingPort={r1.get('timingPort')}")
            self._start_event_reader(event_port)

            print("[6/7] SETUP #2 (H.264 main screen + 48 kHz LPCM media audio)...")
            screen_conn_id = 1001
            audio_conn_id = 1002
            streams_req: List[dict] = [{"type": 110, "streamConnectionID": screen_conn_id}]
            if self.send_audio:
                streams_req.append(
                    {
                        "type": 100,
                        "audioType": "media",
                        "audioFormat": 0x8000,  # 48 kHz stereo LPCM
                        "audioLatencyMs": 40,
                        "streamConnectionID": audio_conn_id,
                    }
                )
            setup2 = plistlib.dumps({"streams": streams_req}, fmt=plistlib.FMT_BINARY)
            st, _, body = self._rtsp("SETUP", "rtsp://localhost/1", "application/x-apple-binary-plist", setup2)
            assert st == 200, f"SETUP #2 HTTP {st}"
            r2 = plistlib.loads(body)
            screen_port = None
            audio_port = None
            for entry in r2.get("streams", []):
                if entry.get("type") == 110:
                    screen_port = int(entry["dataPort"])
                elif entry.get("type") == 100:
                    audio_port = int(entry["dataPort"])
            assert screen_port is not None, f"MG4Play rejected screen stream: {r2}"
            print(f"      OK — screenPort={screen_port} audioPort={audio_port}")

            print("[7/7] RECORD (activating CarPlay session on MG4Play)...")
            st, _, _ = self._rtsp("RECORD", "rtsp://localhost/1")
            assert st == 200, f"RECORD HTTP {st}"

            self._start_screen_sender(screen_port, screen_conn_id)
            if audio_port is not None:
                self._start_audio_sender(audio_port, audio_conn_id)
            print(
                f"\n=== LIVE CARPLAY SIMULATION ACTIVE ({self.duration_sec}s) ===\n"
                "  - Check MG4 screen for animated SMPTE bars + sliding white bar\n"
                "  - Tap MG4 screen: a red/white crosshair should jump under your finger!\n"
                "  - Press Ctrl+C to end cleanly.\n"
            )

            end_at = time.monotonic() + self.duration_sec
            while time.monotonic() < end_at and not self.stop_event.is_set():
                time.sleep(1.0)
                st, _, _ = self._rtsp("POST", "/feedback")
                if st != 200:
                    print(f"      [WARN] /feedback HTTP {st}")
                    break

            print("Sending TEARDOWN...")
            self._rtsp("TEARDOWN", "rtsp://localhost/1")
            print(f"=== SIMULATION FINISHED CLEANLY (touches received: {self.touch_count}) ===")
        except KeyboardInterrupt:
            print("\nInterrupted; sending TEARDOWN...")
            try:
                self._rtsp("TEARDOWN", "rtsp://localhost/1")
            except Exception:
                pass
        finally:
            self.stop_event.set()
            if self.ctrl_sock:
                try:
                    self.ctrl_sock.close()
                except Exception:
                    pass
            self.forwarder.cleanup()


def main() -> int:
    parser = argparse.ArgumentParser(description="PC iPhone CarPlay simulator for MG4Play")
    parser.add_argument("--host", default="127.0.0.1", help="MG4 Wi-Fi IP address (or 127.0.0.1 with --adb)")
    parser.add_argument("--port", type=int, default=7001, help="MG4Play AirPlay port (default: 7001)")
    parser.add_argument("--adb", action="store_true", help="Auto-forward TCP ports over ADB (USB/TCP)")
    parser.add_argument("--duration", type=int, default=60, help="Session duration in seconds (default: 60)")
    parser.add_argument("--fps", type=int, default=15, help="Simulated video FPS (default: 15)")
    parser.add_argument("--no-audio", action="store_true", help="Disable audio stream")
    parser.add_argument("--skip-mfi-verify", action="store_true", help="Skip X.509 ECDSA check (for fake MFi)")
    parser.add_argument("--size", default="", help="Optional video size override WxH (e.g. 1920x1080)")
    args = parser.parse_args()

    size_override: Optional[Tuple[int, int]] = None
    if args.size:
        parts = args.size.lower().split("x")
        if len(parts) == 2:
            size_override = (int(parts[0]), int(parts[1]))

    sim = CarPlaySimulator(
        host=args.host,
        port=args.port,
        use_adb=args.adb,
        duration_sec=args.duration,
        fps=args.fps,
        send_audio=not args.no_audio,
        verify_mfi_cert=not args.skip_mfi_verify,
        size_override=size_override,
    )
    sim.run()
    return 0


if __name__ == "__main__":
    sys.exit(main())
