"""Native OCR worker. Its only inbound data comes from inherited pipe handles."""

from pathlib import Path
import os
import struct
import sys


# -I discards the script directory. Restore only the installed, adjacent modules.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from recognition import MAX_REQUEST_BYTES, InputError, decode_png, encode_response, load_engine, recognize_image


REQUEST_LENGTH = struct.Struct("<I")
RESPONSE_HEADER = struct.Struct("<HI")


def respond(output_stream, status, body):
    status, data = encode_response(status, body)
    output_stream.write(RESPONSE_HEADER.pack(status, len(data)))
    output_stream.write(data)
    output_stream.flush()


def serve(input_stream, output_stream, engine):
    respond(output_stream, 200, {"status": "ready"})
    while True:
        header = input_stream.read(REQUEST_LENGTH.size)
        if not header or len(header) != REQUEST_LENGTH.size:
            return
        length, = REQUEST_LENGTH.unpack(header)
        if length < 1 or length > MAX_REQUEST_BYTES:
            respond(output_stream, 413, {"error": "request_exceeds_limit"})
            return
        data = input_stream.read(length)
        if len(data) != length:
            return
        try:
            respond(output_stream, 200, recognize_image(engine, decode_png(data)))
        except InputError as error:
            respond(output_stream, error.status, {"error": error.reason})
        except Exception:
            respond(output_stream, 500, {"error": "ocr_inference_failed"})


def main():
    import msvcrt

    read_handle, write_handle, model_root, scratch = sys.argv[1:]
    # AppContainer may rewrite known environment paths before Python starts.
    for name in ("TEMP", "TMP", "HOME", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "XDG_CACHE_HOME", "HF_HOME"):
        os.environ[name] = scratch
    with (os.fdopen(msvcrt.open_osfhandle(int(read_handle), os.O_BINARY | os.O_RDONLY), "rb") as requests,
          os.fdopen(msvcrt.open_osfhandle(int(write_handle), os.O_BINARY | os.O_WRONLY), "wb") as responses):
        try:
            engine = load_engine(Path(model_root))
        except Exception:
            respond(responses, 503, {"error": "ocr_model_initialization_failed"})
            return 1
        serve(requests, responses, engine)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
