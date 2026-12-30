"""One disposable, memory-only browser image per review. No grant or file path."""
from base64 import b64encode
from hashlib import sha256
from multiprocessing.shared_memory import SharedMemory
import re
from struct import Struct
import zlib

from .review_inbox import canonical


WIDTH, HEIGHT, LIMIT = 480, 192, 24_576
_HEADER = Struct(">8sI32s32s")
_MAGIC = b"SGPNG001"
_SIZE = _HEADER.size + LIMIT


def _name(offer):
    key = offer["id"]
    if type(key) is not str or not re.fullmatch("[a-f0-9]{32}", key):
        raise ValueError("Invalid lab review ID")
    return "sg_preview_" + key


def _binding(offer, sequence):
    # Include the displayed fields, destination and expiry as well as the owner and page revision.
    if (type(sequence) is not int or not 1 <= sequence <= 32
            or type(offer["revision"]) is not int or offer["revision"] < 1
            or offer["profile"] != "default" or offer["operation"] != "save_order"
            or type(offer["session_id"]) is not str or not offer["session_id"]
            or type(offer["run_id"]) is not str or not offer["run_id"]):
        raise ValueError("Invalid lab preview scope")
    return sha256(canonical([offer, sequence]).encode("utf-8")).digest()


def _valid_png(data):
    """Bound both the wire size and decoded size of a Chromium RGB or RGBA still."""
    if (type(data) is not bytes or not 57 <= len(data) <= LIMIT
            or not data.startswith(b"\x89PNG\r\n\x1a\n")):
        return False
    pos = 8
    compressed = bytearray()
    stride = None
    while pos + 12 <= len(data):
        length = int.from_bytes(data[pos:pos + 4], "big")
        end = pos + 8 + length
        if end + 4 > len(data):
            return False
        kind = data[pos + 4:pos + 8]
        body = data[pos + 8:end]
        if zlib.crc32(data[pos + 4:end]) != int.from_bytes(data[end:end + 4], "big"):
            return False
        if pos == 8:
            if kind != b"IHDR" or length != 13:
                return False
            width, height, depth, colour, comp, filt, interlace = Struct(">IIBBBBB").unpack(body)
            if ((width, height, depth, comp, filt, interlace) != (WIDTH, HEIGHT, 8, 0, 0, 0)
                    or colour not in (2, 6)):
                return False
            stride = 1 + WIDTH * (3 if colour == 2 else 4)
        elif kind == b"IDAT":
            compressed.extend(body)
        elif kind == b"IEND":
            if length or end + 4 != len(data) or not compressed:
                return False
            inflater = zlib.decompressobj()
            try:
                pixels = inflater.decompress(compressed, stride * HEIGHT + 1)
            except zlib.error:
                return False
            return (inflater.eof and not inflater.unused_data and len(pixels) == stride * HEIGHT
                    and all(filter_byte <= 4 for filter_byte in pixels[::stride]))
        elif compressed or kind not in (b"sRGB", b"cHRM", b"gAMA", b"pHYs"):
            return False
        pos = end + 4
    return False


class PreviewBuffer:
    """The controller alone owns, wipes and unlinks the segment."""
    def __init__(self):
        self._segment = None
        self._used = False

    def publish(self, offer, sequence, png_bytes):
        if self._used:
            raise ValueError("A lab preview cannot be reused")
        if not _valid_png(png_bytes):
            raise ValueError("Invalid lab preview image")
        name = _name(offer)
        header = _HEADER.pack(_MAGIC, len(png_bytes), _binding(offer, sequence), sha256(png_bytes).digest())
        self._used = True
        self._segment = SharedMemory(name=name, create=True, size=_SIZE)
        try:
            self._segment.buf[_HEADER.size:_HEADER.size + len(png_bytes)] = png_bytes
            self._segment.buf[:_HEADER.size] = header
        except BaseException:
            self.close()
            raise
        return True

    def close(self):
        segment, self._segment = self._segment, None
        self._used = True
        if segment is None:
            return
        try:
            segment.buf[:_SIZE] = bytes(_SIZE)
        finally:
            try:
                segment.unlink()
            except FileNotFoundError:
                pass
            finally:
                segment.close()


def read_preview(offer, sequence):
    """Return no image if the owner closed it, or any metadata or bytes disagree."""
    try:
        scope = _binding(offer, sequence)
        segment = SharedMemory(name=_name(offer), create=False, track=False)
        try:
            # Windows may round a newly opened view up to the system page size.
            if segment.size < _SIZE:
                return None
            header = bytes(segment.buf[:_HEADER.size])
            magic, length, binding, digest = _HEADER.unpack(header)
            if magic != _MAGIC or not 57 <= length <= LIMIT or binding != scope:
                return None
            png = bytes(segment.buf[_HEADER.size:_HEADER.size + length])
            if (sha256(png).digest() != digest or not _valid_png(png)
                    or header != segment.buf[:_HEADER.size]):
                return None
        finally:
            segment.close()
    except (OSError, ValueError, KeyError, TypeError, BufferError):
        return None
    return dict(version=1, review_id=offer["id"], run_id=offer["run_id"],
                session_id=offer["session_id"], profile=offer["profile"],
                revision=offer["revision"], sequence=sequence, mime="image/png",
                width=WIDTH, height=HEIGHT, sha256=digest.hex(), data=b64encode(png).decode("ascii"))
