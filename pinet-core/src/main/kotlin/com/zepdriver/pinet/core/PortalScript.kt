package com.zepdriver.pinet.core

/**
 * The one program PiNet installs on the Pi, as [PortalFiles.SCRIPT_PATH].
 * Kept as a string rather than a resource file so it cannot go missing in
 * packaging; the tests write it out and run it under python3.
 *
 * Standard library only, Python 3.11 or newer. No dollar sign and no triple
 * quote may appear in it, as it sits in a Kotlin raw string.
 */
internal const val PORTAL_REDIRECT_PY = """#!/usr/bin/env python3
# PiNet captive portal helper. Installed and managed by the PiNet app; changes
# made here are overwritten.
#
# Reads every *.conf in the directory given as the only argument (one per
# network interface that has a portal) and, for each, runs
#   - an HTTP server on HTTP_LISTEN that answers every request with a redirect
#     to the user's web app on this Pi, which is what makes phones and laptops
#     show their "sign in to network" page, and
#   - when DNS_LISTEN is set, a DNS server that answers every name with
#     DNS_ANSWER, so the redirect is reached even with no internet upstream.
# The firewall rules in pinet-portal.nft steer each interface's web and DNS
# traffic to its own pair of ports, so the port alone says which portal a
# request belongs to, and the address the request arrived on is the Pi's
# address on that network.
import glob
import html
import os
import socket
import struct
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import quote

DNS_TTL = 5  # seconds; short, so a device forgets the fake answers once it leaves


def read_conf(path):
    conf = {}
    with open(path, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                conf[key] = value
    return conf


def make_handler(port, path):
    # Keep what is already legal in a URL; escape spaces, non-ASCII and the like.
    safe_path = quote(path, safe="/?&=#%:+,;@!\x24'()*~-._[]")

    class Redirect(BaseHTTPRequestHandler):
        server_version = "PiNet"
        sys_version = ""
        timeout = 15  # drop clients that connect and say nothing

        def redirect(self):
            host = self.connection.getsockname()[0]
            where = "http://%s%s%s" % (host, "" if port == 80 else ":%d" % port, safe_path)
            link = html.escape(where, quote=True)
            body = (
                '<!DOCTYPE html><html><head><meta http-equiv="refresh" content="0; url=%s">'
                '<title>Redirecting</title></head><body><a href="%s">Continue</a></body></html>\n'
                % (link, link)
            ).encode()
            self.send_response(302)
            self.send_header("Location", where)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        do_GET = do_HEAD = do_POST = do_PUT = do_DELETE = do_OPTIONS = do_PATCH = redirect

        def log_message(self, format, *args):
            pass

    return Redirect


def dns_reply(query, answer_ip):
    # Answers the one question in query: A with answer_ip, anything else with no data.
    if len(query) < 12:
        return None
    flags, questions = struct.unpack("!HH", query[2:6])
    if flags & 0x8000:  # a response, not a query
        return None
    recursion_desired = flags & 0x0100
    if flags & 0x7800 or questions != 1:  # not a standard query
        return query[:2] + struct.pack("!HHHHH", 0x8004 | recursion_desired, 0, 0, 0, 0)
    end = 12
    try:
        while query[end]:
            if query[end] & 0xC0:  # compression has no place in a question
                return None
            end += query[end] + 1
        qtype, qclass = struct.unpack("!HH", query[end + 1:end + 5])
    except (IndexError, struct.error):
        return None
    end += 5
    answer = b""
    if qclass == 1 and qtype in (1, 255):
        answer = b"\xc0\x0c" + struct.pack("!HHIH", 1, 1, DNS_TTL, 4) + socket.inet_aton(answer_ip)
    head = struct.pack("!HHHHH", 0x8480 | recursion_desired, 1, 1 if answer else 0, 0, 0)
    return query[:2] + head + query[12:end] + answer


def serve_dns(sock, answer_ip):
    while True:
        try:
            query, client = sock.recvfrom(2048)
            reply = dns_reply(query, answer_ip)
            if reply:
                sock.sendto(reply, client)
        except OSError:
            pass


def main():
    conf_dir = sys.argv[1]
    started = 0
    for path in sorted(glob.glob(os.path.join(conf_dir, "*.conf"))):
        conf = read_conf(path)
        handler = make_handler(int(conf["PORT"]), conf.get("URL_PATH") or "/")
        web = ThreadingHTTPServer(("0.0.0.0", int(conf["HTTP_LISTEN"])), handler)
        web.daemon_threads = True
        threading.Thread(target=web.serve_forever, daemon=True).start()
        if conf.get("DNS_LISTEN"):
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.bind(("0.0.0.0", int(conf["DNS_LISTEN"])))
            threading.Thread(target=serve_dns, args=(sock, conf["DNS_ANSWER"]), daemon=True).start()
        started += 1
    if not started:
        sys.exit("no portal configured in " + conf_dir)
    threading.Event().wait()


if __name__ == "__main__":
    main()
"""
