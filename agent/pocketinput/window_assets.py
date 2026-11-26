from PIL import Image, ImageDraw


def glyph(name, extent, ink, background=None):
    size = extent * 3
    image = Image.new("RGBA", (size, size), background or (0, 0, 0, 0))
    draw = ImageDraw.Draw(image)

    def points(*values):
        return tuple(round(value * size / 24) for value in values)

    def line(*values):
        draw.line(points(*values), fill=ink, width=max(1, round(size / 10)), joint="curve")

    def rectangle(box, radius=2):
        draw.rounded_rectangle(points(*box), radius=max(1, round(radius * size / 24)),
                               outline=ink, width=max(1, round(size / 12)))

    if name == "monitor":
        rectangle((2, 3, 22, 17))
        line(12, 17, 12, 21)
        line(7, 21, 17, 21)
    elif name == "phone":
        rectangle((6, 1, 18, 23), 3)
        line(10, 4, 14, 4)
    elif name == "play":
        draw.polygon(points(6, 3, 21, 12, 6, 21), fill=ink)
    elif name == "pointer":
        draw.polygon(points(5, 2, 5, 19, 10, 15, 14, 22, 17, 20, 13, 13, 20, 13), fill=ink)
    elif name in ("target", "settings"):
        draw.ellipse(points(5, 5, 19, 19), outline=ink, width=max(1, round(size / 10)))
        line(12, 2, 12, 7)
        line(12, 17, 12, 22)
        line(2, 12, 7, 12)
        line(17, 12, 22, 12)
        if name == "settings":
            line(4, 4, 8, 8)
            line(16, 16, 20, 20)
            line(4, 20, 8, 16)
            line(16, 8, 20, 4)
    elif name == "down":
        line(4, 8, 12, 16, 20, 8)
    elif name == "brand":
        line(5, 9, 5, 6, 6, 5, 9, 5)
        line(15, 5, 18, 5, 19, 6, 19, 9)
        line(5, 15, 5, 18, 6, 19, 9, 19)
        line(15, 19, 18, 19, 19, 18, 19, 15)
        draw.ellipse(points(10, 10, 14, 14), fill=ink)
    return image.resize((extent, extent), Image.Resampling.LANCZOS)
