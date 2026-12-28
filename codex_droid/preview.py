"""Decode one archived image from stdin in a short-lived, resource-limited process."""

import resource
import sys


def main():
    if sys.platform.startswith("linux"):
        resource.setrlimit(resource.RLIMIT_AS, (512 * 1024**2, 512 * 1024**2))
    resource.setrlimit(resource.RLIMIT_CPU, (5, 6))
    from PIL import Image, ImageOps

    side = 1440 if sys.argv[1] == "large" else 360
    with Image.open(sys.stdin.buffer, formats=("JPEG", "PNG", "GIF", "WEBP")) as image:
        if image.width * image.height > 64_000_000:
            raise ValueError("Image too large")
        image.thumbnail((side, side), Image.Resampling.LANCZOS)
        frame = ImageOps.exif_transpose(image).convert("RGBA")
        rgb = Image.new("RGB", frame.size, "white")
        rgb.paste(frame, mask=frame.getchannel("A"))
        rgb.save(sys.stdout.buffer, "JPEG", quality=86 if side > 360 else 76)


if __name__ == "__main__":
    main()
