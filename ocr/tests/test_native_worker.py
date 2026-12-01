from io import BytesIO
import json
import unittest
from unittest.mock import patch

from native_worker import REQUEST_LENGTH, RESPONSE_HEADER, serve
from recognition import MAX_REQUEST_BYTES


def read_reply(stream):
    status, size = RESPONSE_HEADER.unpack(stream.read(RESPONSE_HEADER.size))
    return status, json.loads(stream.read(size))


class NativeWorkerTest(unittest.TestCase):
    def test_emits_ready_then_one_result_per_private_pipe_frame(self):
        output = BytesIO()
        payload = b"synthetic PNG"
        requests = BytesIO(REQUEST_LENGTH.pack(len(payload)) + payload)
        expected = {"engineVersion": "fixture", "blocks": [], "tables": []}
        with patch("native_worker.decode_png") as decode, patch("native_worker.recognize_image", return_value=expected):
            serve(requests, output, object())
        decode.assert_called_once_with(payload)
        output.seek(0)
        self.assertEqual(read_reply(output), (200, {"status": "ready"}))
        self.assertEqual(read_reply(output), (200, expected))
        self.assertFalse(output.read(1))

    def test_rejects_oversized_frame_without_consuming_a_body(self):
        output = BytesIO()
        requests = BytesIO(REQUEST_LENGTH.pack(MAX_REQUEST_BYTES + 1) + b"fixture")
        with patch("native_worker.decode_png") as decode:
            serve(requests, output, object())
        decode.assert_not_called()
        self.assertEqual(requests.read(), b"fixture")
        output.seek(0)
        self.assertEqual(read_reply(output), (200, {"status": "ready"}))
        self.assertEqual(read_reply(output), (413, {"error": "request_exceeds_limit"}))


if __name__ == "__main__":
    unittest.main()
