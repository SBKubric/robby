#!/usr/bin/env python3
"""One INVITE over TLS with a hand-made identity (test/run-check.sh, step 5g).

pjsua always sends its own login in From, so the checks of a forged caller use
this client: any From, optional extra headers, digest credentials of the
account --login (its password in the environment variable SIP_PASSWORD), or no
credentials at all. It answers the server's challenge once: a second 401/407 is
a refusal. Prints one line per message and, last, "final: CODE reason".
Exit code 0 when the server gave a final response, whatever it is.
"""

import argparse
import base64
import hashlib
import os
import re
import secrets
import socket
import ssl
import sys


def parse_args():
    p = argparse.ArgumentParser()
    p.add_argument('--server', default='127.0.0.1:5061')
    p.add_argument('--domain', required=True, help='SIP domain, also the TLS name to verify')
    p.add_argument('--ca', required=True)
    p.add_argument('--to', required=True, help='user part of the called address')
    p.add_argument('--from-uri', required=True)
    p.add_argument('--login', help='digest user name; without it no credentials are sent')
    p.add_argument('--header', action='append', default=[], help='extra header line, repeatable')
    p.add_argument('--timeout', type=float, default=15)
    return p.parse_args()


def h(algorithm, text):
    return hashlib.new({'MD5': 'md5', 'SHA-256': 'sha256'}[algorithm], text.encode()).hexdigest()


def credentials(challenge, login, password, method, uri):
    """Digest response (RFC 2617/7616) to one WWW-/Proxy-Authenticate value."""
    d = {k.lower(): q or v for k, q, v in re.findall(r'(\w+)=(?:"([^"]*)"|([^\s,]+))', challenge)}
    algorithm = d.get('algorithm', 'MD5')
    ha1 = h(algorithm, f'{login}:{d["realm"]}:{password}')
    ha2 = h(algorithm, f'{method}:{uri}')
    out = [f'username="{login}"', f'realm="{d["realm"]}"', f'nonce="{d["nonce"]}"', f'uri="{uri}"',
           f'algorithm={algorithm}']
    if 'auth' in re.split(r'[ ,]+', d.get('qop', '')):
        cnonce, nc = secrets.token_hex(8), '00000001'
        response = h(algorithm, f'{ha1}:{d["nonce"]}:{nc}:{cnonce}:auth:{ha2}')
        out += ['qop=auth', f'nc={nc}', f'cnonce="{cnonce}"']
    else:
        response = h(algorithm, f'{ha1}:{d["nonce"]}:{ha2}')
    out.append(f'response="{response}"')
    if 'opaque' in d:
        out.append(f'opaque="{d["opaque"]}"')
    return 'Digest ' + ', '.join(out)


class Client:
    def __init__(self, args):
        self.args = args
        host, port = args.server.rsplit(':', 1)
        context = ssl.create_default_context(cafile=args.ca)
        raw = socket.create_connection((host, int(port)), timeout=args.timeout)
        self.sock = context.wrap_socket(raw, server_hostname=args.domain)
        self.ip, self.port = self.sock.getsockname()[:2]
        self.buffer = b''
        self.uri = f'sip:{args.to}@{args.domain}'
        self.call_id = secrets.token_hex(12)
        self.from_tag = secrets.token_hex(6)

    def request(self, method, cseq, branch, to_tag='', extra=(), body=''):
        lines = [
            f'{method} {self.uri} SIP/2.0',
            f'Via: SIP/2.0/TLS {self.ip}:{self.port};branch={branch};rport',
            'Max-Forwards: 70',
            f'From: <{self.args.from_uri}>;tag={self.from_tag}',
            f'To: <{self.uri}>{to_tag}',
            f'Call-ID: {self.call_id}',
            f'CSeq: {cseq} {method}',
            *extra,
        ]
        if body:
            lines.append('Content-Type: application/sdp')
        lines += [f'Content-Length: {len(body)}', '', body]
        self.sock.sendall('\r\n'.join(lines).encode())

    def message(self):
        """Next message from the server: (start line, [(lower-case name, value)])."""
        while True:
            self.buffer = self.buffer.lstrip(b'\r\n')  # keepalives
            head, separator, rest = self.buffer.partition(b'\r\n\r\n')
            if separator:
                start, *lines = head.decode(errors='replace').split('\r\n')
                headers = [(n.strip().lower(), v.strip()) for n, _, v in (line.partition(':') for line in lines)]
                length = int(next((v for n, v in headers if n in ('content-length', 'l')), 0))
                if len(rest) >= length:
                    self.buffer = rest[length:]
                    return start, headers
            data = self.sock.recv(65536)
            if not data:
                raise ConnectionError('the server closed the connection')
            self.buffer += data

    def sdp(self):
        key = base64.b64encode(secrets.token_bytes(30)).decode()
        return '\r\n'.join([
            'v=0', f'o=- 1 1 IN IP4 {self.ip}', 's=-', f'c=IN IP4 {self.ip}', 't=0 0',
            'm=audio 4200 RTP/SAVP 0', 'a=rtpmap:0 PCMU/8000', 'a=sendrecv',
            f'a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:{key}', ''])

    def invite(self, cseq, auth=()):
        """Sends an INVITE, returns its final response (already ACKed)."""
        branch = 'z9hG4bK' + secrets.token_hex(8)
        extra = [f'Contact: <sip:test@{self.ip}:{self.port};transport=tls>', 'User-Agent: robby-identity-check',
                 'Allow: INVITE, ACK, CANCEL, BYE', *self.args.header, *auth]
        self.request('INVITE', cseq, branch, extra=extra, body=self.sdp())
        print(f'sent: INVITE {self.uri} From: <{self.args.from_uri}>'
              + ''.join(f' | {line}' for line in self.args.header)
              + (f' | credentials of {self.args.login}' if auth else ' | no credentials'))
        while True:
            start, headers = self.message()
            if not start.startswith('SIP/2.0 ') or (f'{cseq} INVITE') not in [v for n, v in headers if n == 'cseq']:
                continue
            print('got:  ' + start[len('SIP/2.0 '):])
            code = int(start.split()[1])
            if code < 200:
                continue
            to = next(v for n, v in headers if n in ('to', 't'))
            tag = re.search(r';tag=[^;>\s]+$', to)
            # For a refusal the ACK belongs to the INVITE's transaction; a 2xx
            # is only acknowledged, the caller of this script ends the call by
            # closing the connection (robby's client rejects, so it never is).
            self.request('ACK', cseq, branch if code >= 300 else branch + 'a', to_tag=tag.group(0) if tag else '')
            return code, start, headers


def main():
    args = parse_args()
    client = Client(args)
    code, start, headers = client.invite(1)
    if code in (401, 407) and args.login:
        name, reply = {401: ('www-authenticate', 'Authorization'),
                       407: ('proxy-authenticate', 'Proxy-Authorization')}[code]
        # One answer, to the first challenge offered (Flexisip: SHA-256, MD5).
        challenge = next(v for n, v in headers if n == name)
        value = credentials(challenge, args.login, os.environ['SIP_PASSWORD'], 'INVITE', client.uri)
        code, start, headers = client.invite(2, [f'{reply}: {value}'])
    print('final: ' + start[len('SIP/2.0 '):])


if __name__ == '__main__':
    try:
        main()
    except (OSError, ssl.SSLError) as e:
        print(f'final: none ({e})')
        sys.exit(1)
