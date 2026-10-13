#!/usr/bin/env python3
"""Real libopus packet -> BLE-fragmented writer -> ffmpeg decoder regression.
Requires a JDK and ffmpeg with libopus; tests a standard container independently of
Android's device codec. Zero pre-skip intentionally retains encoder lead/tail delay.
"""
import os
from pathlib import Path
import shutil
import struct
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
JDK = os.environ.get('JAVA_HOME', '')
JAVA = str(Path(JDK) / 'bin/java') if JDK else shutil.which('java')
JAVAC = str(Path(JDK) / 'bin/javac') if JDK else shutil.which('javac')
FFMPEG = shutil.which('ffmpeg')


def run(*args):
    return subprocess.run(args, check=True, capture_output=True).stdout


def packets(data):
    cursor, packet = 0, bytearray()
    result = []
    while cursor < len(data):
        assert data[cursor:cursor + 4] == b'OggS'
        count = data[cursor + 26]
        laces = data[cursor + 27:cursor + 27 + count]
        payload = cursor + 27 + count
        for length in laces:
            packet.extend(data[payload:payload + length])
            payload += length
            if length < 255:
                result.append(bytes(packet))
                packet.clear()
        cursor = payload
    assert not packet
    return result


with tempfile.TemporaryDirectory(prefix='ogg-opus-test-') as temp:
    work = Path(temp)
    run(FFMPEG, '-hide_banner', '-loglevel', 'error', '-f', 'lavfi', '-i',
        'sine=frequency=440:sample_rate=16000:duration=1.5', '-ac', '1', '-c:a',
        'libopus', '-application', 'voip', '-frame_duration', '60', str(work / 'source.ogg'))
    audio_packets = packets((work / 'source.ogg').read_bytes())[2:]
    assert audio_packets
    fixture = b''.join(struct.pack('<I', len(p)) + p for p in audio_packets)
    (work / 'packets.bin').write_bytes(fixture)
    run(JAVAC, '-d', temp, str(ROOT / 'app/src/main/java/com/lightsail/camerabletest/OggOpusWriter.java'),
        str(ROOT / 'tests/OggOpusWriterTest.java'))
    run(JAVA, '-cp', temp, 'com.lightsail.camerabletest.OggOpusWriterTest')
    decoded_results = []
    for mtu in (23, 247, 517):
        result = work / f'recording-{mtu}.ogg'
        run(JAVA, '-cp', temp, 'com.lightsail.camerabletest.OggOpusWriterTest',
            str(work / 'packets.bin'), str(result), str(mtu - 3 - 16))
        assert packets(result.read_bytes())[2:] == audio_packets
        decoded = run(FFMPEG, '-hide_banner', '-loglevel', 'error', '-xerror', '-i',
                      str(result), '-f', 's16le', '-ac', '1', '-ar', '48000', '-')
        pcm = struct.unpack('<' + 'h' * (len(decoded) // 2), decoded)
        assert len(pcm) == len(audio_packets) * 2880
        assert max(abs(s) for s in pcm) > 1000
        decoded_results.append(decoded)
    assert all(pcm == decoded_results[0] for pcm in decoded_results)
    print('Real Opus -> MTU 23/247/517 -> Ogg -> decoded PCM identical; all checks passed')
