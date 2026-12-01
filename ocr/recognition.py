"""Image limits and CPU inference shared by both OCR transports."""

from io import BytesIO
import json
import os

from adapter import adapt
from models import MODEL_ROOT, model_parameters


MAX_REQUEST_BYTES = 32 * 1024 * 1024
MAX_RESPONSE_BYTES = 8 * 1024 * 1024
MAX_PIXELS = 24_000_000
MAX_SIDE = 10_000


class InputError(Exception):
    def __init__(self, status, reason):
        self.status = status
        self.reason = reason


def decode_png(data):
    import numpy as np
    from PIL import Image

    try:
        with Image.open(BytesIO(data), formats=("PNG",)) as image:
            width, height = image.size
            if width * height > MAX_PIXELS or max(width, height) > MAX_SIDE:
                raise InputError(413, "image_dimensions_exceed_limit")
            if getattr(image, "n_frames", 1) != 1:
                raise InputError(400, "expected_one_png_page")
            rgba = image.convert("RGBA")
            white = Image.new("RGBA", image.size, "white")
            white.alpha_composite(rgba)
            return np.ascontiguousarray(np.asarray(white.convert("RGB"))[:, :, ::-1])
    except Image.DecompressionBombError:
        raise InputError(413, "image_dimensions_exceed_limit") from None
    except (OSError, SyntaxError, ValueError):
        raise InputError(400, "invalid_png") from None


def load_engine(model_root=MODEL_ROOT):
    # Disable remote probing before importing PaddleX and require every active model path.
    os.environ["PADDLE_PDX_DISABLE_MODEL_SOURCE_CHECK"] = "True"
    weights = model_parameters(model_root)
    from paddleocr import PPStructureV3

    return PPStructureV3(
        device="cpu",
        cpu_threads=4,
        enable_mkldnn=False,
        use_doc_orientation_classify=True,
        use_doc_unwarping=False,
        use_textline_orientation=False,
        use_seal_recognition=False,
        use_table_recognition=True,
        use_formula_recognition=False,
        use_chart_recognition=False,
        use_region_detection=False,
        **weights,
    )


def recognize_image(engine, image):
    prediction, = engine.predict(
        image,
        use_table_orientation_classify=False,
        use_ocr_results_with_table_cells=False,
    )
    height, width = image.shape[:2]
    return adapt(prediction, width, height)


def encode_response(status, body):
    data = json.dumps(body, ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode("utf-8")
    if len(data) > MAX_RESPONSE_BYTES:
        return 500, b'{"error":"ocr_response_exceeds_limit"}'
    return status, data
