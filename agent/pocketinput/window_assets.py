from functools import cache
from importlib.resources import files

from PIL import Image


@cache
def _alpha(name):
    with files(__package__).joinpath("ui_icons", f"{name}.png").open("rb") as source, Image.open(source) as icon:
        return icon.convert("RGBA").getchannel("A")


def icon_image(name, extent, ink, background=None):
    size = (extent, extent)
    image = Image.new("RGBA", size, ink)
    image.putalpha(_alpha(name).resize(size, Image.Resampling.LANCZOS))
    if background is not None:
        image = Image.alpha_composite(Image.new("RGBA", size, background), image)
    return image
