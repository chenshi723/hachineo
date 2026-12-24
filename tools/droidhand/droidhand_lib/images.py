# SPDX-License-Identifier: Apache-2.0
"""Pure image helpers for DroidHand CLI (optional Pillow with stdlib fallback)."""

from __future__ import annotations

import io
import os
import struct
import tempfile
import threading
import time

from .client import CliError

_SHOT_SEQ_LOCK = threading.Lock()
_SHOT_SEQ = 0


def has_pillow() -> bool:
    try:
        import PIL  # noqa: F401
        return True
    except Exception:
        return False


def image_dimensions(data: bytes):
    """读取 PNG/JPEG 尺寸；优先 Pillow，缺失时用文件头解析。"""
    try:
        from PIL import Image
        with Image.open(io.BytesIO(data)) as image:
            return image.size
    except Exception:
        pass  # Pillow missing or unreadable; fall back to stdlib header parser
    if len(data) >= 24 and data[:8] == b"\x89PNG\r\n\x1a\n":
        return struct.unpack(">II", data[16:24])
    if len(data) >= 4 and data[:2] == b"\xff\xd8":
        index = 2
        while index + 9 < len(data):
            if data[index] != 0xFF:
                index += 1
                continue
            marker = data[index + 1]
            index += 2
            if marker in (0xD8, 0xD9):
                continue
            if marker == 0xDA:
                break
            if index + 2 > len(data):
                break
            segment = struct.unpack(">H", data[index:index + 2])[0]
            if marker in (0xC0, 0xC1, 0xC2, 0xC3, 0xC5, 0xC6, 0xC7,
                          0xC9, 0xCA, 0xCB, 0xCD, 0xCE, 0xCF) and index + 7 <= len(data):
                height, width = struct.unpack(">HH", data[index + 3:index + 7])
                return width, height
            if segment < 2:
                break
            index += segment
    return None


def apply_grid(data: bytes, fmt: str, quality: int):
    """用 Pillow 在截图上叠加 0-1000 半透明网格；Pillow 不可用返回 None。"""
    try:
        from PIL import Image, ImageDraw, ImageFont
    except Exception:
        return None
    try:
        image = Image.open(io.BytesIO(data)).convert("RGBA")
    except Exception:
        return None

    width, height = image.size
    overlay = Image.new("RGBA", (width, height), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    line_color = (0, 229, 255, 78)
    line_width = max(1, round(width / 1700))

    for step in range(11):
        x = round(step * (width - 1) / 10)
        y = round(step * (height - 1) / 10)
        draw.line([(x, 0), (x, height - 1)], fill=line_color, width=line_width)
        draw.line([(0, y), (width - 1, y)], fill=line_color, width=line_width)

    font_size = max(14, round(width / 80))
    font = None
    for path in ("/system/fonts/Roboto-Regular.ttf", "/system/fonts/Roboto-Bold.ttf",
                 "DejaVuSans.ttf"):
        try:
            font = ImageFont.truetype(path, font_size)
            break
        except Exception:
            continue
    if font is None:
        try:
            font = ImageFont.load_default(size=font_size)
        except Exception:
            font = ImageFont.load_default()

    pad = max(2, font_size // 6)
    for step in range(11):
        label = str(step * 100)
        bbox = draw.textbbox((0, 0), label, font=font)
        text_w = bbox[2] - bbox[0]
        text_h = bbox[3] - bbox[1]
        x = round(step * (width - 1) / 10)
        y = round(step * (height - 1) / 10)

        tx = min(max(2, x - text_w // 2), max(2, width - text_w - 2))
        ty = 2
        draw.rectangle([tx - pad, ty - pad, tx + text_w + pad, ty + text_h + pad],
                       fill=(0, 0, 0, 145))
        draw.text((tx, ty), label, font=font, fill=(255, 255, 255, 240))

        if step == 0:
            continue
        tx = 2
        ty = min(max(2, y - text_h // 2), max(2, height - text_h - 2))
        draw.rectangle([tx - pad, ty - pad, tx + text_w + pad, ty + text_h + pad],
                       fill=(0, 0, 0, 145))
        draw.text((tx, ty), label, font=font, fill=(255, 255, 255, 240))

    result = Image.alpha_composite(image, overlay).convert("RGB")
    buffer = io.BytesIO()
    try:
        if fmt in ("jpg", "jpeg"):
            result.save(buffer, "JPEG", quality=max(30, min(quality, 100)))
        else:
            result.save(buffer, "PNG")
    except Exception:
        return None
    return buffer.getvalue()


def annotate_action_frame(image_bytes: bytes, command: str, args, screen_size) -> bytes:
    """在截图上标注动作落点/轨迹；缺 Pillow 或损坏图片时原样返回字节。"""
    try:
        from PIL import Image, ImageDraw
    except Exception:
        return image_bytes
    try:
        img = Image.open(io.BytesIO(image_bytes)).convert("RGBA")
    except Exception:
        return image_bytes

    w, h = img.size
    sw = int(screen_size[0]) if screen_size and len(screen_size) >= 2 and screen_size[0] else w
    sh = int(screen_size[1]) if screen_size and len(screen_size) >= 2 and screen_size[1] else h
    norm = bool(getattr(args, "norm", False))

    def _map_pt(px, py):
        if norm:
            return (round(float(px) * (w - 1) / 1000.0), round(float(py) * (h - 1) / 1000.0))
        return (round(float(px) * w / max(1, sw)), round(float(py) * h / max(1, sh)))

    overlay = Image.new("RGBA", (w, h), (0, 0, 0, 0))
    draw = ImageDraw.Draw(overlay)
    stroke = max(2, round(w / 220))

    if command in ("tap", "longpress"):
        xy = getattr(args, "xy", None)
        if xy and len(xy) == 2:
            mx, my = _map_pt(xy[0], xy[1])
            r = max(12, round(w / 32))
            draw.ellipse([mx - r, my - r, mx + r, my + r], outline=(255, 23, 68, 230), width=stroke)
            draw.line([(mx - r - 6, my), (mx + r + 6, my)], fill=(255, 23, 68, 230), width=stroke)
            draw.line([(mx, my - r - 6), (mx, my + r + 6)], fill=(255, 23, 68, 230), width=stroke)
    elif command == "input":
        x, y = getattr(args, "x", None), getattr(args, "y", None)
        if x is not None and y is not None:
            mx, my = _map_pt(x, y)
            r = max(10, round(w / 36))
            draw.rectangle([mx - r * 2, my - r, mx + r * 2, my + r],
                           outline=(0, 229, 255, 230), width=stroke)
    elif command in ("swipe", "drag"):
        x1 = getattr(args, "x1", None)
        y1 = getattr(args, "y1", None)
        x2 = getattr(args, "x2", None)
        y2 = getattr(args, "y2", None)
        if None not in (x1, y1, x2, y2):
            p1 = _map_pt(x1, y1)
            p2 = _map_pt(x2, y2)
            draw.line([p1, p2], fill=(0, 229, 255, 230), width=max(3, stroke))
            r = max(6, round(w / 70))
            draw.ellipse([p1[0] - r, p1[1] - r, p1[0] + r, p1[1] + r], fill=(0, 230, 118, 230))
            draw.ellipse([p2[0] - r, p2[1] - r, p2[0] + r, p2[1] + r], fill=(255, 23, 68, 230))
    elif command == "pinch":
        cx = getattr(args, "cx", None)
        cy = getattr(args, "cy", None)
        if cx is not None and cy is not None:
            mx, my = _map_pt(cx, cy)
            r = max(18, round(w / 20))
            draw.ellipse([mx - r, my - r, mx + r, my + r], outline=(255, 145, 0, 230), width=stroke)

    out = Image.alpha_composite(img, overlay).convert("RGB")
    buf = io.BytesIO()
    out.save(buf, "JPEG", quality=75)
    return buf.getvalue()


def next_shot_path(tmp_dir: str, ext: str) -> str:
    global _SHOT_SEQ
    with _SHOT_SEQ_LOCK:
        _SHOT_SEQ += 1
        seq = _SHOT_SEQ
    ts = time.strftime("%Y%m%d-%H%M%S")
    return os.path.join(tmp_dir, f"shot-{ts}-{os.getpid()}-{seq}.{ext}")


def write_shot_atomic(filename: str, data: bytes) -> None:
    directory = os.path.dirname(os.path.abspath(filename))
    if directory:
        try:
            os.makedirs(directory, exist_ok=True)
        except OSError as exc:
            raise CliError(f"无法创建目录 {directory}（{exc}）",
                           error="shot_write_failed", code=2)
    tmp_path = None
    try:
        with tempfile.NamedTemporaryFile(
            mode="wb", dir=directory or ".", prefix=".shot.",
            suffix=".tmp", delete=False,
        ) as handle:
            tmp_path = handle.name
            handle.write(data)
            handle.flush()
        os.replace(tmp_path, filename)
        tmp_path = None
    except OSError as exc:
        if tmp_path:
            try:
                os.unlink(tmp_path)
            except OSError:
                pass  # best-effort cleanup of failed atomic shot write
        raise CliError(f"无法写入 {filename}（{exc}）",
                       error="shot_write_failed", code=2)
