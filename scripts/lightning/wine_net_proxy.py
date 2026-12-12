#!/usr/bin/env python3
"""A small HTTP proxy on 127.0.0.1 for programs that run inside Wine.

Why this exists (proven Studio failure):
    The MT5 installer downloads the terminal package from download.mql5.com
    inside Wine. On the Studio that download stays at 0.0 MB for the full
    timeout, while curl on the host reaches the same CDN in 0.19 s. Wine
    does its own DNS lookup and opens its own sockets, so a broken resolver,
    a blocked IPv6 route or a Path-MTU blackhole on the phone network stops
    it, even when the host is fine.

With this proxy, Wine opens one plain TCP connection to 127.0.0.1 and the
host does the name lookup and the connection. Only TLS runs inside Wine,
and that is pure CPU work, so a network buff can no longer stall it.

Usage:  wine_net_proxy.py --port 8877
"""
import argparse
import socket
import threading

BUFSIZE = 65536


def _pipe(src: socket.socket, dst: socket.socket) -> None:
    try:
        while True:
            data = src.recv(BUFSIZE)
            if not data:
                break
            dst.sendall(data)
    except OSError:
        pass
    finally:
        for sock in (src, dst):
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass


def _read_head(conn: socket.socket) -> bytes:
    data = b""
    while b"\r\n\r\n" not in data and len(data) < 65536:
        chunk = conn.recv(4096)
        if not chunk:
            break
        data += chunk
    return data


def _handle(conn: socket.socket) -> None:
    try:
        head = _read_head(conn)
        if not head:
            conn.close()
            return
        lines = head.split(b"\r\n")
        parts = lines[0].split()
        if len(parts) < 2:
            conn.close()
            return
        method, target = parts[0].decode("latin-1"), parts[1].decode("latin-1")

        if method.upper() == "CONNECT":
            host, _, port = target.partition(":")
            upstream = socket.create_connection((host, int(port or 443)), timeout=30)
            conn.sendall(b"HTTP/1.1 200 Connection established\r\n\r\n")
            threading.Thread(target=_pipe, args=(upstream, conn), daemon=True).start()
            _pipe(conn, upstream)
            return

        # A plain proxy request: the request line carries the full URL.
        if not target.startswith("http://"):
            conn.sendall(b"HTTP/1.1 400 Bad Request\r\n\r\n")
            conn.close()
            return
        rest = target[len("http://"):]
        hostport, _, path = rest.partition("/")
        host, _, port = hostport.partition(":")
        upstream = socket.create_connection((host, int(port or 80)), timeout=30)
        lines[0] = ("%s /%s %s" % (method, path, parts[2])).encode("latin-1")
        upstream.sendall(b"\r\n".join(lines))
        threading.Thread(target=_pipe, args=(upstream, conn), daemon=True).start()
        _pipe(conn, upstream)
    except OSError:
        try:
            conn.sendall(b"HTTP/1.1 502 Bad Gateway\r\n\r\n")
        except OSError:
            pass
        conn.close()


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=8877)
    args = parser.parse_args()
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", args.port))
    server.listen(64)
    print("wine net proxy listening on 127.0.0.1:%d" % args.port, flush=True)
    while True:
        conn, _addr = server.accept()
        threading.Thread(target=_handle, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
