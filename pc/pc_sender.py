"""PC Audio Sender: streams Windows system audio to the phone app over WiFi (UDP)."""
import socket
import struct
import threading
import time
import tkinter as tk
from tkinter import ttk

import numpy as np
import pyaudiowpatch as pyaudio

BEACON_PORT = 50001   # PC announces itself here (broadcast)
DATA_PORT = 50002     # phone says HELLO here, PC sends audio back
CLIENT_TIMEOUT = 6.0  # drop phone if no HELLO for this long (seconds)


class Streamer:
    def __init__(self):
        self.p = pyaudio.PyAudio()
        self.clients = {}            # (ip, port) -> last seen time
        self.lock = threading.Lock()
        self.stream = None
        self.seq = 0
        self.rate = 48000
        self.channels = 2
        self.alive = True
        self.name = socket.gethostname()

        self.sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.sock.bind(("0.0.0.0", DATA_PORT))

        self.bsock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.bsock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)

        threading.Thread(target=self._recv_loop, daemon=True).start()
        threading.Thread(target=self._beacon_loop, daemon=True).start()

    # ---- devices ----
    def loopback_devices(self):
        return list(self.p.get_loopback_device_info_generator())

    def default_loopback(self):
        try:
            return self.p.get_default_wasapi_loopback()
        except Exception:
            devs = self.loopback_devices()
            return devs[0] if devs else None

    # ---- network loops ----
    def _recv_loop(self):
        while self.alive:
            try:
                data, addr = self.sock.recvfrom(256)
            except OSError:
                break
            if data.startswith(b"HELLO"):
                with self.lock:
                    self.clients[addr] = time.time()
            elif data.startswith(b"BYE"):
                with self.lock:
                    self.clients.pop(addr, None)

    def _beacon_loop(self):
        msg = b"PCAUDIO1|" + self.name.encode("utf-8", "ignore")
        while self.alive:
            try:
                self.bsock.sendto(msg, ("255.255.255.255", BEACON_PORT))
            except OSError:
                pass
            now = time.time()
            with self.lock:
                for a in [a for a, t in self.clients.items() if now - t > CLIENT_TIMEOUT]:
                    del self.clients[a]
            time.sleep(1.0)

    def client_count(self):
        with self.lock:
            return len(self.clients)

    # ---- capture ----
    def start(self, dev):
        self.stop()
        self.rate = int(dev["defaultSampleRate"])
        in_ch = int(dev["maxInputChannels"])
        self.channels = min(in_ch, 2)
        frames = self.rate // 100  # 10 ms chunks = low delay

        def callback(in_data, frame_count, time_info, status):
            data = in_data
            if in_ch > 2:
                arr = np.frombuffer(data, dtype=np.int16).reshape(-1, in_ch)[:, :2]
                data = arr.tobytes()
            frame_bytes = self.channels * 2
            max_payload = (1400 // frame_bytes) * frame_bytes  # stay under WiFi MTU
            with self.lock:
                targets = list(self.clients.keys())
            if targets:
                for off in range(0, len(data), max_payload):
                    self.seq = (self.seq + 1) & 0xFFFFFFFF
                    packet = struct.pack(">cBII", b"A", self.channels, self.rate,
                                         self.seq) + data[off:off + max_payload]
                    for t in targets:
                        try:
                            self.sock.sendto(packet, t)
                        except OSError:
                            pass
            return (None, pyaudio.paContinue)

        self.stream = self.p.open(
            format=pyaudio.paInt16, channels=in_ch, rate=self.rate,
            frames_per_buffer=frames, input=True,
            input_device_index=dev["index"], stream_callback=callback)
        self.stream.start_stream()

    def stop(self):
        if self.stream is not None:
            try:
                self.stream.stop_stream()
                self.stream.close()
            except Exception:
                pass
            self.stream = None

    def running(self):
        return self.stream is not None


def main():
    s = Streamer()
    devices = s.loopback_devices()
    if not devices:
        print("No loopback audio devices found.")
        return
    names = [d["name"] for d in devices]
    default = s.default_loopback()

    root = tk.Tk()
    root.title("PC Audio Sender")
    root.geometry("460x220")

    ttk.Label(root, text="Audio source (what to share):").pack(pady=(14, 4))
    combo = ttk.Combobox(root, values=names, state="readonly", width=56)
    combo.pack()
    combo.current(next((i for i, d in enumerate(devices)
                        if default and d["index"] == default["index"]), 0))

    status = ttk.Label(root, text="Stopped")
    status.pack(pady=10)
    btn = ttk.Button(root)
    btn.pack()

    def toggle():
        if s.running():
            s.stop()
        else:
            s.start(devices[combo.current()])

    def refresh():
        btn.config(text="Stop sharing" if s.running() else "Start sharing")
        combo.config(state="disabled" if s.running() else "readonly")
        n = s.client_count()
        status.config(text=("Sharing - " if s.running() else "Stopped - ") +
                      f"{n} phone(s) connected")
        root.after(500, refresh)

    btn.config(command=toggle)
    refresh()

    def on_close():
        s.stop()
        s.alive = False
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    root.mainloop()


if __name__ == "__main__":
    main()
