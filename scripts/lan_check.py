#!/usr/bin/env python3
"""Checks the running server from another machine on the same LAN, using only the network.

Covers discovery, descriptions, browsing, paging, HEAD, ranges, overlap, seeks and disconnects.
Bytes are compared with a local copy (--reference NAME=FILE) or with the debug fixture pattern.
Output contains no addresses, URLs or titles.
"""
import argparse, concurrent.futures, http.client, json, random, re, socket, struct, sys, time
import urllib.parse, xml.etree.ElementTree as ET
from xml.sax.saxutils import escape

DEVICE = "urn:schemas-upnp-org:device:MediaServer:1"
CDS = "urn:schemas-upnp-org:service:ContentDirectory:1"
CMS = "urn:schemas-upnp-org:service:ConnectionManager:1"
NS = {"d": "urn:schemas-upnp-org:device-1-0", "l": "urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/",
      "dc": "http://purl.org/dc/elements/1.1/"}
results = []


def check(name, ok, detail=""):
    results.append((name, bool(ok)))
    print(f"{'PASS' if ok else 'FAIL'}  {name}" + (f"  ({detail})" if detail else ""), flush=True)
    return ok


def byte_at(position):
    return ((position * 0x9E3779B97F4A7C15) & 0xFFFFFFFFFFFFFFFF) >> 56


def pattern(first, count):
    return bytes(byte_at(first + i) for i in range(count))


def discover(model, timeout, target=DEVICE):
    """Returns (seconds, headers) of the first matching server."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, struct.pack("b", 2))
    sock.settimeout(0.5)
    query = f'M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: "ssdp:discover"\r\nMX: 1\r\nST: {target}\r\n\r\n'
    start = time.monotonic()
    sent = 0
    while time.monotonic() - start < timeout:
        if time.monotonic() - start >= sent * 1.5:
            sock.sendto(query.encode(), ("239.255.255.250", 1900))
            sent += 1
        try:
            data, _ = sock.recvfrom(4096)
        except TimeoutError:
            continue
        lines = data.decode(errors="replace").split("\r\n")
        headers = {l.split(":", 1)[0].strip().lower(): l.split(":", 1)[1].strip() for l in lines[1:] if ":" in l}
        if model in headers.get("server", ""):
            return time.monotonic() - start, headers
    return None


class Server:
    def __init__(self, location):
        url = urllib.parse.urlsplit(location)
        self.host, self.port = url.hostname, url.port
        self.location = url.path

    def request(self, method, path, headers=None, body=None, limit=None):
        connection = http.client.HTTPConnection(self.host, self.port, timeout=20)
        try:
            connection.request(method, path, body=body, headers=headers or {})
            response = connection.getresponse()
            return response, response.read() if limit is None else response.read(limit)
        finally:
            connection.close()

    def soap(self, control, service, action, **arguments):
        inner = "".join(f"<{k}>{escape(str(v))}</{k}>" for k, v in arguments.items())
        body = ('<?xml version="1.0"?><s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body>'
                f'<u:{action} xmlns:u="{service}">{inner}</u:{action}></s:Body></s:Envelope>')
        response, data = self.request("POST", control, {"SOAPACTION": f'"{service}#{action}"', "Content-Type": "text/xml"}, body.encode())
        return response.status, ET.fromstring(data)

    def browse(self, object_id, flag="BrowseDirectChildren", start=0, count=0):
        status, xml = self.soap("/upnp/cds/control", CDS, "Browse", ObjectID=object_id, BrowseFlag=flag,
                                Filter="*", StartingIndex=start, RequestedCount=count, SortCriteria="")
        if status != 200:
            raise RuntimeError(f"browse failed with {status}")
        return ET.fromstring(xml.find(".//Result").text), int(xml.find(".//TotalMatches").text)

    def walk(self, object_id="0", depth=4):
        didl, _ = self.browse(object_id)
        for node in didl:
            if node.tag.endswith("container") and depth:
                yield from self.walk(node.get("id"), depth - 1)
            elif node.tag.endswith("item"):
                resource = node.find("l:res", NS)
                yield node.find("dc:title", NS).text, resource, urllib.parse.urlsplit(resource.text).path


def check_media(server, label, resource, path, read_expected):
    info = resource.get("protocolInfo").split(":")
    size = int(resource.get("size"))
    head, _ = server.request("HEAD", path, {"getcontentFeatures.dlna.org": "1", "transferMode.dlna.org": "Streaming"})
    check(f"{label}: HEAD matches the listing",
          head.status == 200 and int(head.headers["Content-Length"]) == size and head.headers["Content-Type"] == info[2]
          and head.headers["Accept-Ranges"] == "bytes" and head.headers["contentFeatures.dlna.org"] == info[3])
    block = 256 * 1024
    ranges = {"first byte": (0, 0), "last byte": (size - 1, size - 1), "block boundary": (block - 7, block + 7),
              "middle": (size // 2, size // 2 + 99_999), "80 percent": (size * 8 // 10, size * 8 // 10 + 9_999)}
    if size > 1 << 32:
        ranges["above 4 GiB"] = ((1 << 32) - 5, (1 << 32) + 5)
    timings = []
    for name, (first, last) in ranges.items():
        last = min(last, size - 1)
        start = time.monotonic()
        response, data = server.request("GET", path, {"Range": f"bytes={first}-{last}"})
        timings.append(time.monotonic() - start)
        check(f"{label}: {name}", response.status == 206 and response.headers["Content-Range"] == f"bytes {first}-{last}/{size}"
              and int(response.headers["Content-Length"]) == last - first + 1 and data == read_expected(first, last - first + 1))
    response, data = server.request("GET", path, {"Range": "bytes=-1000"})
    check(f"{label}: suffix range", response.status == 206 and data == read_expected(size - 1000, 1000))
    response, _ = server.request("GET", path, {"Range": f"bytes={size}-"})
    check(f"{label}: range past the end", response.status == 416 and response.headers["Content-Range"] == f"bytes */{size}")
    response, data = server.request("GET", path, limit=100_000)
    check(f"{label}: full GET starts at zero", response.status == 200 and int(response.headers["Content-Length"]) == size and data == read_expected(0, 100_000))
    print(f"      seek latency: median {sorted(timings)[len(timings) // 2] * 1000:.0f} ms, worst {max(timings) * 1000:.0f} ms")

    rng = random.Random(7)
    def seek(_):
        first = rng.randrange(0, size - 70_000)
        response, data = server.request("GET", path, {"Range": f"bytes={first}-{first + 65_535}"})
        return response.status == 206 and data == read_expected(first, 65_536)
    with concurrent.futures.ThreadPoolExecutor(4) as pool:
        check(f"{label}: 40 overlapping random seeks", all(pool.map(seek, range(40))))
    for _ in range(10):
        server.request("GET", path, {"Range": f"bytes={rng.randrange(0, size)}-"}, limit=1000)
    response, data = server.request("GET", path, {"Range": "bytes=0-9"})
    check(f"{label}: still answers after 10 abrupt disconnects", response.status == 206 and data == read_expected(0, 10))


def throughput(server, path, size, seconds):
    connection = http.client.HTTPConnection(server.host, server.port, timeout=20)
    connection.request("GET", path)
    response = connection.getresponse()
    start, total = time.monotonic(), 0
    while time.monotonic() - start < seconds:
        chunk = response.read(1 << 18)
        if not chunk:
            break
        total += len(chunk)
    elapsed = time.monotonic() - start
    connection.close()
    print(f"      throughput: {total * 8 / elapsed / 1e6:.1f} Mb/s over {elapsed:.1f} s")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--server", default="CloudTvBridge", help="text expected in the SSDP SERVER header")
    parser.add_argument("--reference", action="append", default=[], metavar="TITLE=FILE", help="local copy of a published video")
    parser.add_argument("--fixture", action="store_true", help="published items come from the debug fixture provider")
    parser.add_argument("--absent", action="store_true", help="pass only if no server is found")
    parser.add_argument("--save", help="write the current media path here, for a later --stale check")
    parser.add_argument("--stale", help="pass only if the media path saved in this file is dead")
    parser.add_argument("--throughput", type=float, default=0, metavar="SECONDS")
    options = parser.parse_args()

    if options.stale:
        saved = json.load(open(options.stale))
        server = Server(saved["location"])
        try:
            status = server.request("GET", saved["path"], {"Range": "bytes=0-0"})[0].status
        except (OSError, http.client.HTTPException):
            status = None
        check("old media URL is dead", status in (None, 404), "no answer" if status is None else f"status {status}")
    found = discover(options.server, 5 if options.absent else 15)
    if options.absent:
        check("server is not discoverable", found is None)
    if options.absent or options.stale:
        sys.exit(0 if all(ok for _, ok in results) else 1)

    if not check("discovery by M-SEARCH", found, f"{found[0]:.2f} s" if found else "no answer"):
        sys.exit(1)
    headers = found[1]
    check("search response names", headers["st"] == DEVICE and headers["usn"].endswith("::" + DEVICE) and headers.get("ext") == "")
    for target in ("upnp:rootdevice", CDS, CMS):
        answer = discover(options.server, 6, target)
        check(f"search for {target.split(':')[-2] if ':1' in target else target}", answer and answer[1]["st"] == target)
    server = Server(headers["location"])
    response, data = server.request("GET", server.location)
    device = ET.fromstring(data)
    check("device description", response.status == 200 and device.find(".//d:UDN", NS).text == headers["usn"].split("::")[0])
    for service in device.iterfind(".//d:service", NS):
        path = service.find("d:SCPDURL", NS).text
        response, data = server.request("GET", path)
        check(f"service description {path.rsplit('/', 1)[-1]}", response.status == 200 and ET.fromstring(data).tag.endswith("scpd"))
    status, xml = server.soap("/upnp/cms/control", CMS, "GetProtocolInfo")
    check("GetProtocolInfo", status == 200 and "http-get:*:video/mp4:" in xml.find(".//Source").text)
    status, xml = server.soap("/upnp/cds/control", CDS, "Search")
    check("unsupported action is refused cleanly", status == 500 and xml.find(".//{*}errorCode").text == "401")

    didl, total = server.browse("0")
    paged = [node.get("id") for i in range(total) for node in server.browse("0", start=i, count=1)[0]]
    check("browse and paging agree", total == len(didl) and paged == [n.get("id") for n in didl], f"{total} at the root")
    items = list(server.walk())
    check("videos are published", items, f"{len(items)} in total")
    if options.save and items:
        with open(options.save, "w") as file:
            json.dump({"location": headers["location"], "path": items[0][2]}, file)

    references = dict(pair.split("=", 1) for pair in options.reference)
    for index, (title, resource, path) in enumerate(items):
        size = int(resource.get("size") or 0)
        if title in references:
            file = open(references[title], "rb")
            def expected(first, count, file=file, lock=__import__("threading").Lock()):
                with lock:
                    file.seek(first)
                    return file.read(count)
            check_media(server, f"item-{index}", resource, path, expected)
        elif options.fixture and size > 1 << 20 and title in ("plain.mp4", "huge.mp4"):
            check_media(server, f"item-{index}", resource, path, pattern)
        else:
            continue
        if options.throughput:
            throughput(server, path, size, options.throughput)

    response, _ = server.request("GET", "/m/guess.mp4")
    check("unknown media URL", response.status == 404)
    response, _ = server.request("GET", server.location, {"Host": "example.com"})
    check("foreign Host header", response.status == 403)
    failed = [name for name, ok in results if not ok]
    print(f"\n{len(results) - len(failed)}/{len(results)} checks passed")
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
