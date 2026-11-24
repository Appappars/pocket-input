import pytest
import qrcode
from pocketinput.optical_marker import optical_image


@pytest.mark.parametrize("side", [80, 432, 479, 480])
def test_optical_reference_uses_fixed_public_qr_and_integer_modules(side):
    image = optical_image(side).convert("L")
    reference = qrcode.QRCode(version=2, error_correction=qrcode.constants.ERROR_CORRECT_M, border=4)
    reference.add_data(b"PocketInput:monitor:v1", optimize=0)
    reference.make(fit=False)
    matrix = reference.get_matrix()
    assert len(matrix) == 33
    assert image.size == (side, side)
    scale = side // len(matrix)
    offset = (side - len(matrix) * scale) // 2
    for row, modules in enumerate(matrix):
        for column, black in enumerate(modules):
            x = offset + column * scale
            y = offset + row * scale
            value = 0 if black else 255
            assert image.crop((x, y, x + scale, y + scale)).getextrema() == (value, value)
    # The version-2 symbol has black at both outermost finder columns, inside the quiet zone.
    inside = offset + 4 * scale
    outside = offset + (33 - 4) * scale
    assert image.point(lambda value: 255 - value).getbbox() == (inside, inside, outside, outside)
