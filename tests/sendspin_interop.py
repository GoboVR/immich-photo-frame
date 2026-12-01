# /// script
# requires-python = ">=3.12"
# dependencies = ["aiosendspin[server]==11.0.0"]
# ///
"""Drive the frame's Sendspin player with the real server library (see InteropTest.kt)."""

import asyncio
import logging
import sys

from aiosendspin.noise.keys import Identity
from aiosendspin.noise.pairing import PairingAttempt
from aiosendspin.noise.pairing_token import decode_psk_token
from aiosendspin.noise.trust_store import InMemoryServerPairingStore
from aiosendspin.models.types import PairMethod
from aiosendspin.server.audio import AudioFormat
from aiosendspin.server.roles.metadata.state import Metadata
from aiosendspin.server.server import SendspinServer


async def until(what, check, timeout=15):
    async with asyncio.timeout(timeout):
        while not check():
            await asyncio.sleep(0.1)
    print("ok:", what)


async def play(client):
    stream = client.group.start_stream()
    fmt = AudioFormat(sample_rate=48000, bit_depth=16, channels=2)
    for _ in range(20):
        stream.prepare_audio(bytes(48000 // 10 * 4), fmt)
        await stream.commit_audio()
    await asyncio.sleep(3)
    await client.group.stop()
    await asyncio.sleep(0.5)


async def main(url, token_text):
    logging.basicConfig(level=logging.WARNING)
    token = decode_psk_token(token_text)
    server = SendspinServer(
        asyncio.get_running_loop(),
        Identity.generate(),
        "Interop",
        pairing_store=InMemoryServerPairingStore(),
        allow_noncompliant_clients=False,  # any deviation from the spec fails the test
    )
    try:
        server.connect_to_client(url)
        client_id = token.client_id
        await until("handshake", lambda: (c := server.get_client(client_id)) is not None and c.is_connected)
        await server.trust_unpaired(client_id)
        client = server.get_client(client_id)
        await until("player role", lambda: client.role("player@v1") is not None)
        await asyncio.sleep(2)  # clock sync
        client.group.group_role("metadata").set_metadata(Metadata(title="Test Tone"))
        client.role("player@v1").set_volume(37)
        await play(client)

        await server.initiate_pairing(
            client_id,
            PairingAttempt(method=PairMethod.PAIRING_PSK, pairing_psk=token.pairing_psk, client_id=client_id),
        )
        print("ok: paired")
        await asyncio.sleep(2)
        client = server.get_client(client_id)
        await until("reconnected", lambda: client.is_connected and client.role("player@v1") is not None)
        await play(client)
    finally:
        await server.close()


asyncio.run(main(*sys.argv[1:]))
