"""Loopback-only checks. Run with python3 backend/scripts/test-vpn-bridge.py on Linux."""
import asyncio
import contextlib
import errno
import ipaddress
import runpy
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch

bridge = runpy.run_path(str(Path(__file__).with_name('vpn-bridge.py')))


class BridgeTest(unittest.IsolatedAsyncioTestCase):
    async def test_replaced_interface_does_not_wait_for_idle_tunnel(self):
        async def hold(reader, writer):
            try:
                await reader.read()
            finally:
                writer.close()

        async with await asyncio.start_server(hold, '127.0.0.1', 0) as backend:
            port = backend.sockets[0].getsockname()[1]
            args = SimpleNamespace(interface="lo", listen="127.0.0.2", server="127.0.0.1", port=port,
                                   clients=ipaddress.ip_network("127.0.0.1/32"))
            index = 16
            def address(*_):
                if index is None:
                    raise OSError(errno.ENODEV, "VPN device removed")
                return index

            async def connect():
                while True:
                    try:
                        reader, writer = await asyncio.open_connection(args.listen, port)
                        break
                    except ConnectionRefusedError:
                        await asyncio.sleep(0.01)
                writer.write(f"CONNECT 127.0.0.1:{port} HTTP/1.1\r\n\r\n".encode())
                self.assertIn(b'200', await reader.readuntil(b'\r\n\r\n'))
                return reader, writer

            run = bridge["run"]
            with patch.dict(run.__globals__, local_address=address, CHECK_INTERVAL=0.05):
                task = asyncio.create_task(run(args))
                writer = None
                try:
                    reader, writer = await asyncio.wait_for(connect(), 2)
                    for replacement in (17, None):
                        index = replacement
                        with contextlib.suppress(ConnectionResetError):
                            self.assertEqual(await asyncio.wait_for(reader.read(), 2), b'')
                        writer.close()
                        if index is None:
                            with self.assertRaises(ConnectionRefusedError):
                                await asyncio.open_connection(args.listen, port)
                            index = 18
                        reader, writer = await asyncio.wait_for(connect(), 2)
                        self.assertFalse(task.done())
                finally:
                    if writer:
                        writer.close()
                    task.cancel()
                    with contextlib.suppress(asyncio.CancelledError):
                        await task

    async def test_only_one_destination_from_the_selected_subnet(self):
        async def echo(reader, writer):
            try:
                writer.write(await reader.readexactly(5))
                await writer.drain()
            finally:
                writer.close()

        async with await asyncio.start_server(echo, '127.0.0.1', 0) as backend:
            port = backend.sockets[0].getsockname()[1]
            args = SimpleNamespace(interface="lo", listen="127.0.0.2", server="127.0.0.1", port=port,
                                   clients=ipaddress.ip_network("127.0.0.1/32"))
            task = asyncio.create_task(bridge['serve'](args))
            try:
                await asyncio.sleep(0)
                await asyncio.sleep(0)
                for source, host, expected in [
                    ('127.0.0.1', '127.0.0.1', b'200'),
                    ('127.0.0.1', '127.0.0.3', b'403'),
                    ('127.0.0.3', '127.0.0.1', b''),
                ]:
                    reader, writer = await asyncio.open_connection(args.listen, port, local_addr=(source, 0))
                    try:
                        writer.write(f'CONNECT {host}:{port} HTTP/1.1\r\n\r\nhello'.encode())
                        if not expected:
                            with contextlib.suppress(ConnectionResetError):
                                self.assertEqual(await reader.read(), b'')
                            continue
                        headers = await reader.readuntil(b'\r\n\r\n')
                        self.assertEqual(headers.split()[1], expected)
                        if expected == b'200':
                            self.assertEqual(await reader.readexactly(5), b'hello')
                    finally:
                        writer.close()
            finally:
                task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await task


if __name__ == '__main__':
    unittest.main()
