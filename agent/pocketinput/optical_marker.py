"""Public monitor reference used for optical diagnostics."""

import qrcode
from PIL import Image
from qrcode.image.pil import PilImage

PAYLOAD = b"PocketInput:monitor:v1"
VERSION = 2
BORDER = 4
MODULES = 17 + 4 * VERSION + 2 * BORDER


def optical_image(side: int) -> Image.Image:
    scale = side // MODULES
    if scale < 1:
        raise ValueError("Monitor reference is too small")
    qr = qrcode.QRCode(version=VERSION, error_correction=qrcode.constants.ERROR_CORRECT_M,
                       box_size=scale, border=BORDER)
    qr.add_data(PAYLOAD, optimize=0)
    qr.make(fit=False)
    code = qr.make_image(image_factory=PilImage).get_image()
    margin = (side - MODULES * scale) // 2
    image = Image.new("RGB", (side, side), "white")
    image.paste(code, (margin, margin))
    return image
