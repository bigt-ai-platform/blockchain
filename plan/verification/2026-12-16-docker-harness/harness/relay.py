#!/usr/bin/env python3
import os, socket, sys, threading, signal, time

def pipe(src, dst):
    try:
        while True:
            data = src.recv(65536)
            if not data:
                break
            dst.sendall(data)
    except Exception:
        pass
    finally:
        try:
            dst.shutdown(socket.SHUT_WR)
        except Exception:
            pass

def handle(conn, target_kind, target):
    try:
        if target_kind == 'unix':
            other = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            other.connect(target)
        else:
            host, port = target.rsplit(':', 1)
            other = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            other.connect((host, int(port)))
    except Exception:
        try:
            conn.close()
        except Exception:
            pass
        return
    t = threading.Thread(target=pipe, args=(other, conn), daemon=True)
    t.start()
    pipe(conn, other)
    try:
        other.close()
    except Exception:
        pass
    try:
        conn.close()
    except Exception:
        pass

def main():
    if len(sys.argv) != 5:
        raise SystemExit('usage: relay.py tcp-listen|unix-listen <addr> tcp-connect|unix-connect <target>')
    listen_kind, listen_addr, target_kind, target = sys.argv[1:5]
    if listen_kind == 'tcp-listen':
        host, port = listen_addr.rsplit(':', 1)
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind((host, int(port)))
    elif listen_kind == 'unix-listen':
        try:
            os.unlink(listen_addr)
        except FileNotFoundError:
            pass
        srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
        srv.bind(listen_addr)
    else:
        raise SystemExit('bad listen kind')
    srv.listen(128)
    target = target.replace('unix-connect','').strip()
    target_kind = target_kind.replace('-connect','').replace('tcp-connect','tcp').replace('unix-connect','unix')
    # Actual arg 3 is tcp-connect or unix-connect
    target_kind = sys.argv[3]
    if target_kind == 'tcp-connect':
        target_kind = 'tcp'
    elif target_kind == 'unix-connect':
        target_kind = 'unix'
    target = sys.argv[4]
    stop = False
    def onterm(sig, frame):
        nonlocal stop
        stop = True
        try: srv.close()
        except Exception: pass
    signal.signal(signal.SIGTERM, onterm)
    while not stop:
        try:
            conn, _ = srv.accept()
        except Exception:
            if stop: break
            continue
        threading.Thread(target=handle, args=(conn, target_kind, target), daemon=True).start()

if __name__ == '__main__':
    main()
