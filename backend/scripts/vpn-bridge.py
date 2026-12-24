#!/usr/bin/env python3
"""Linux-only, fixed-destination HTTP CONNECT bridge for a pinned Ultima LAN server."""
import argparse
import asyncio
import errno
import ipaddress
import socket

CHECK_INTERVAL = 2


def local_address(interface, address):
    # Fail closed when the VPN disappears, is recreated or receives a new address.
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as check:
        check.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, interface)
        check.bind((address, 0))
        return socket.if_nametoindex(interface.decode())


async def forward(source, destination):
    while chunk := await asyncio.wait_for(source.read(65536), 180):
        destination.write(chunk)
        await asyncio.wait_for(destination.drain(), 30)


async def bridge(reader, writer, args):
    peer = ipaddress.IPv4Address(writer.get_extra_info("peername")[0])
    if peer not in args.clients:
        return
    header = await asyncio.wait_for(reader.readuntil(b"\r\n\r\n"), 8)
    target = f"{args.server}:{args.port}"
    request = header.split(b"\r\n", 1)[0]
    if request not in (f"CONNECT {target} HTTP/1.1".encode(), f"CONNECT {target} HTTP/1.0".encode()):
        writer.write(b"HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
        await writer.drain()
        return
    # The destination is never selected by the caller. Only a local listener is allowed.
    upstream, remote = await asyncio.wait_for(
        asyncio.open_connection(str(args.server), args.port, local_addr=(str(args.server), 0)), 4)
    try:
        writer.write(b"HTTP/1.1 200 Connection Established\r\n\r\n")
        await writer.drain()
        tasks = [asyncio.create_task(forward(reader, remote)), asyncio.create_task(forward(upstream, writer))]
        try:
            await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
        finally:
            for task in tasks:
                task.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
    finally:
        remote.close()


async def serve(args):
    interface = args.interface.encode()
    address = str(args.listen)
    active = {}
    closing = False

    async def accept(reader, writer):
        if closing or len(active) >= 64:
            writer.transport.abort()
            return
        active[writer] = asyncio.current_task()
        try:
            await bridge(reader, writer, args)
        except (OSError, EOFError, asyncio.LimitOverrunError):
            pass
        finally:
            writer.close()
            try:
                await writer.wait_closed()
            except OSError:
                pass
            finally:
                active.pop(writer, None)

    index = local_address(interface, address)
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_BINDTODEVICE, interface)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((address, args.port))
        async with await asyncio.start_server(accept, sock=sock, limit=8192) as server:
            try:
                while True:
                    await asyncio.sleep(CHECK_INTERVAL)
                    if local_address(interface, address) != index:
                        return
            finally:
                # Python 3.12 waits for every accepted transport on server exit.
                # A tunnel on a removed interface may never drain its pending writes.
                closing = True
                server.close()
                tasks = list(active.values())
                for writer, task in active.items():
                    writer.transport.abort()
                    task.cancel()
                await asyncio.gather(*tasks, return_exceptions=True)


async def run(args):
    while True:
        try:
            await serve(args)
        except OSError as error:
            # The VPN may recreate the same address with a different interface index.
            if error.errno not in (errno.ENODEV, errno.ENXIO, errno.EADDRNOTAVAIL):
                raise
            await asyncio.sleep(CHECK_INTERVAL)


def options():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--interface", required=True)
    parser.add_argument("--listen", required=True, type=ipaddress.IPv4Address)
    parser.add_argument("--clients", required=True, type=ipaddress.IPv4Network)
    parser.add_argument("--server", required=True, type=ipaddress.IPv4Address)
    parser.add_argument("--port", type=int, default=8443)
    args = parser.parse_args()
    private = [ipaddress.ip_network(block) for block in ("10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16")]
    if (args.listen not in args.clients or args.listen == args.server or not 1 <= args.port <= 65535
            or not any(args.clients.subnet_of(block) for block in private)
            or not any(args.server in block for block in private)
            or not args.interface or len(args.interface.encode()) > 15):
        parser.error("Expected a VPN interface, private VPN subnet and a separate private LAN address")
    return args


if __name__ == "__main__":
    config = options()
    try:
        asyncio.run(run(config))
    except OSError as error:
        raise SystemExit(f"VPN bridge unavailable: {error}")
