#!/usr/bin/env python3
"""
Generate monochrome tintable VectorDrawables for Android Auto / AAOS Now Playing
ContentFormatView (`ic_car_fmt_*.xml` and `ic_auto_source_subsonic.xml`) and
keep `app/src/main/res/raw/keep.xml` in sync.

Usage:
    python3 scripts/generate-car-format-icons.py
"""

from __future__ import annotations

import os
import re
import subprocess
import tempfile
import xml.etree.ElementTree as ET
from pathlib import Path

import numpy as np
from fontTools.pens.boundsPen import BoundsPen
from fontTools.pens.svgPathPen import SVGPathPen
from fontTools.pens.transformPen import TransformPen
from fontTools.ttLib import TTFont
from PIL import Image

ROOT = Path(__file__).resolve().parent.parent
DRAWABLE_DIR = ROOT / "app" / "src" / "main" / "res" / "drawable"
SUBSONIC_PNG = ROOT / "app" / "src" / "main" / "res" / "drawable-nodpi" / "subsonic_icon.png"
KEEP_XML = ROOT / "app" / "src" / "main" / "res" / "raw" / "keep.xml"

def find_font(env_var: str, candidates: list[str]) -> str:
    override = os.environ.get(env_var)
    if override and Path(override).is_file():
        return override
    for path in candidates:
        if Path(path).is_file():
            return path
    raise FileNotFoundError(
        f"Roboto font not found in {candidates}; set {env_var} to a .ttf path."
    )


ROBOTO_REGULAR = find_font(
    "ROBOTO_REGULAR",
    [
        "/usr/share/fonts/roboto/Roboto-Regular.ttf",
        "/usr/share/fonts/truetype/roboto/Roboto-Regular.ttf",
        "/usr/share/fonts/truetype/roboto/unhinted/RobotoTTF/Roboto-Regular.ttf",
    ],
)
ROBOTO_BOLD = find_font(
    "ROBOTO_BOLD",
    [
        "/usr/share/fonts/roboto/Roboto-Bold.ttf",
        "/usr/share/fonts/truetype/roboto/Roboto-Bold.ttf",
        "/usr/share/fonts/truetype/roboto/unhinted/RobotoTTF/Roboto-Bold.ttf",
    ],
)

SPATIAL_DOT = "M9.7,12a2.3,2.3 0 1,0 4.6,0a2.3,2.3 0 1,0 -4.6,0z"
SPATIAL_WAVES = (
    "M7.69,15.88A5.8,5.8 0 0 1 7.69,8.12 "
    "M5.71,18.99A9.4,9.4 0 0 1 5.71,5.01 "
    "M16.31,8.12A5.8,5.8 0 0 1 16.31,15.88 "
    "M18.29,5.01A9.4,9.4 0 0 1 18.29,18.99"
)

SERVICES = [
    ("amazonmusic", "Amazon Music"),
    ("applemusic", "Apple Music"),
    ("bandcamp", "Bandcamp"),
    ("localfiles", "Local Files"),
    ("plex", "Plex"),
    ("soundcloud", "SoundCloud"),
    ("spotify", "Spotify"),
    ("subsonic", "Subsonic"),
    ("youtube", "YouTube"),
]

EXO_QUALITY_SOURCES = {"amazonmusic", "localfiles", "plex", "subsonic"}


def generate_subsonic_source_xml(work_dir: Path) -> str:
    """Trace subsonic_icon.png into a crisp 24x24 monochrome VectorDrawable with portholes."""
    im = Image.open(SUBSONIC_PNG).convert("RGBA")
    arr = np.array(im)
    mask = np.where(arr[:, :, 3] >= 128, 0, 255).astype(np.uint8)
    bmp_path = work_dir / "subsonic_fg_gen.bmp"
    Image.fromarray(mask).save(bmp_path)
    svg = subprocess.check_output(
        ["potrace", str(bmp_path), "-s", "--flat", "-t", "50", "-O", "0.5", "-o", "-"]
    ).decode()
    m = re.search(r'<path d="([^"]+)"', svg, re.S)
    assert m, "potrace failed to output path"
    raw_d = " ".join(m.group(1).split())

    tokens = re.findall(r"[A-Za-z]|-?\d+(?:\.\d+)?", raw_d)
    scale = 22.0 / 2310.0
    ox = 1.0
    oy = 12.0 + (1920.0 * scale) / 2.0

    out = []
    i = 0
    while i < len(tokens):
        cmd = tokens[i]
        i += 1
        if cmd == "M":
            x, y = float(tokens[i]), float(tokens[i + 1])
            i += 2
            out.append(f"M{ox + x * scale:.2f} {oy - y * scale:.2f}")
        elif cmd == "m":
            dx, dy = float(tokens[i]), float(tokens[i + 1])
            i += 2
            out.append(f"m{dx * scale:.2f} {-dy * scale:.2f}")
        elif cmd == "l":
            while i < len(tokens) and not tokens[i].isalpha():
                dx, dy = float(tokens[i]), float(tokens[i + 1])
                i += 2
                out.append(f"l{dx * scale:.2f} {-dy * scale:.2f}")
        elif cmd == "c":
            while i < len(tokens) and not tokens[i].isalpha():
                dx1, dy1, dx2, dy2, dx, dy = [float(tokens[i + k]) for k in range(6)]
                i += 6
                out.append(
                    f"c{dx1 * scale:.2f} {-dy1 * scale:.2f} "
                    f"{dx2 * scale:.2f} {-dy2 * scale:.2f} "
                    f"{dx * scale:.2f} {-dy * scale:.2f}"
                )
        elif cmd in ("z", "Z"):
            out.append("Z")
        else:
            raise ValueError(f"Unexpected potrace command: {cmd}")

    def circle_path(px: float, py: float, r_px: float) -> str:
        vx = ox + (px * 10.0) * scale
        vy = oy - ((192.0 - py) * 10.0) * scale
        vr = (r_px * 10.0) * scale
        return (
            f"M{vx - vr:.2f} {vy:.2f}"
            f"a{vr:.2f} {vr:.2f} 0 1 0 {2 * vr:.2f} 0"
            f"a{vr:.2f} {vr:.2f} 0 1 0 {-2 * vr:.2f} 0Z"
        )

    portholes = (
        circle_path(39.0, 117.0, 8.5)
        + circle_path(66.5, 120.5, 10.0)
        + circle_path(101.0, 123.0, 12.5)
    )
    full_d = "".join(out) + portholes

    xml = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- Android Auto source icon: Subsonic (traced from subsonic_icon.png). Tintable. -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        '    android:width="24dp"\n'
        '    android:height="24dp"\n'
        '    android:viewportWidth="24"\n'
        '    android:viewportHeight="24">\n'
        "    <path\n"
        '        android:fillColor="#FFFFFFFF"\n'
        '        android:fillType="evenOdd"\n'
        f'        android:pathData="{full_d}" />\n'
        "</vector>\n"
    )
    (DRAWABLE_DIR / "ic_auto_source_subsonic.xml").write_text(xml)
    return full_d


def load_source_vector(service_id: str, work_dir: Path) -> dict:
    """Read viewport, optional group translate, fillType, and pathData from ic_auto_source_<id>.xml."""
    path = DRAWABLE_DIR / f"ic_auto_source_{service_id}.xml"
    tree = ET.parse(path)
    root = tree.getroot()
    ns = "{http://schemas.android.com/apk/res/android}"
    vw = float(root.attrib[f"{ns}viewportWidth"])
    vh = float(root.attrib[f"{ns}viewportHeight"])

    group = root.find("group")
    tx = float(group.attrib.get(f"{ns}translateX", "0")) if group is not None else 0.0
    ty = float(group.attrib.get(f"{ns}translateY", "0")) if group is not None else 0.0
    p_el = group.find("path") if group is not None else root.find("path")
    assert p_el is not None
    d = p_el.attrib[f"{ns}pathData"]
    fill_type = p_el.attrib.get(f"{ns}fillType", "nonZero")

    # Measure tight ink bounding box at 4x resolution via rsvg-convert
    scale_px = 4
    w_px = int(round(vw * scale_px))
    h_px = int(round(vh * scale_px))
    fill_rule = "evenodd" if fill_type == "evenOdd" else "nonzero"
    svg = (
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{w_px}" height="{h_px}" '
        f'viewBox="0 0 {vw} {vh}">'
        f'<g transform="translate({tx},{ty})">'
        f'<path fill="#ffffff" fill-rule="{fill_rule}" d="{d}"/>'
        f"</g></svg>"
    )
    tmp_svg = work_dir / f"measure_{service_id}.svg"
    tmp_png = work_dir / f"measure_{service_id}.png"
    tmp_svg.write_text(svg)
    subprocess.check_call(["rsvg-convert", str(tmp_svg), "-o", str(tmp_png)])
    im = Image.open(tmp_png).convert("RGBA")
    alpha = np.array(im)[:, :, 3]
    ys, xs = np.where(alpha > 16)
    min_x = xs.min() / scale_px
    max_x = (xs.max() + 1) / scale_px
    min_y = ys.min() / scale_px
    max_y = (ys.max() + 1) / scale_px

    return {
        "vw": vw,
        "vh": vh,
        "tx": tx,
        "ty": ty,
        "d": d,
        "fill_type": fill_type,
        "bbox": (min_x, min_y, max_x, max_y),
    }


def render_source_group(src: dict, target_x: float = 0.0, max_w: float = 20.0, max_h: float = 20.0) -> tuple[str, float]:
    """Place a source logo so its left ink edge sits at target_x and it's vertically centered in 0..24.
    Returns (xml_group_snippet, right_ink_x).
    """
    min_x, min_y, max_x, max_y = src["bbox"]
    ink_w = max_x - min_x
    ink_h = max_y - min_y
    scale = min(max_w / ink_w, max_h / ink_h)
    scaled_w = ink_w * scale
    scaled_h = ink_h * scale
    # Top-left of scaled ink box in 24dp-tall canvas
    dest_x = target_x
    dest_y = (24.0 - scaled_h) / 2.0
    # Transform: p_canvas = dest + scale * ((p_path + group_t) - min_ink)
    total_tx = dest_x - scale * (min_x - src["tx"])
    total_ty = dest_y - scale * (min_y - src["ty"])
    fill_attr = f'\n            android:fillType="{src["fill_type"]}"' if src["fill_type"] != "nonZero" else ""
    xml = (
        f'    <group\n'
        f'        android:translateX="{total_tx:.3f}"\n'
        f'        android:translateY="{total_ty:.3f}"\n'
        f'        android:scaleX="{scale:.4f}"\n'
        f'        android:scaleY="{scale:.4f}">\n'
        f'        <path\n'
        f'            android:fillColor="#FFFFFFFF"{fill_attr}\n'
        f'            android:pathData="{src["d"]}" />\n'
        f'    </group>'
    )
    return xml, dest_x + scaled_w


def text_to_path(text: str, font_path: str, font_size: float, x0: float, baseline_y: float) -> tuple[str, float, tuple[float, float, float, float]]:
    """Convert text string to a single Android VectorDrawable pathData string + advance width + tight ink bbox."""
    font = TTFont(font_path)
    glyph_set = font.getGlyphSet()
    cmap = font.getBestCmap()
    hmtx = font["hmtx"]
    upem = font["head"].unitsPerEm
    scale = font_size / upem

    # Optional kern table (format 0)
    kern_pairs = {}
    if "kern" in font:
        for table in font["kern"].kernTables:
            if hasattr(table, "kernTable"):
                kern_pairs.update(table.kernTable)

    pen = SVGPathPen(glyph_set)
    bpen = BoundsPen(glyph_set)
    cursor = x0
    prev_glyph = None
    for ch in text:
        gname = cmap[ord(ch)]
        if prev_glyph is not None:
            cursor += kern_pairs.get((prev_glyph, gname), 0) * scale
        tpen = TransformPen(pen, (scale, 0, 0, -scale, cursor, baseline_y))
        glyph_set[gname].draw(tpen)
        tbpen = TransformPen(bpen, (scale, 0, 0, -scale, cursor, baseline_y))
        glyph_set[gname].draw(tbpen)
        cursor += hmtx[gname][0] * scale
        prev_glyph = gname

    d = pen.getCommands()
    bbox = bpen.bounds or (x0, baseline_y, cursor, baseline_y)
    return d, cursor - x0, bbox


def rounded_rect_path(x: float, y: float, w: float, h: float, r: float) -> str:
    return (
        f"M{x + r:.2f} {y:.2f}"
        f"H{x + w - r:.2f}"
        f"A{r:.2f} {r:.2f} 0 0 1 {x + w:.2f} {y + r:.2f}"
        f"V{y + h - r:.2f}"
        f"A{r:.2f} {r:.2f} 0 0 1 {x + w - r:.2f} {y + h:.2f}"
        f"H{x + r:.2f}"
        f"A{r:.2f} {r:.2f} 0 0 1 {x:.2f} {y + h - r:.2f}"
        f"V{y + r:.2f}"
        f"A{r:.2f} {r:.2f} 0 0 1 {x + r:.2f} {y:.2f}Z"
    )


def pill_elements(x: float, label: str, filled: bool, y: float = 3.5, h: float = 17.0, font_size: float = 10.5, pad_x: float = 6.5) -> tuple[list[str], float]:
    """Build VectorDrawable <path> elements for a crisp pill badge (filled with evenOdd cutout or outlined)."""
    raw_d, _, bbox = text_to_path(label, ROBOTO_BOLD, font_size, 0.0, 0.0)
    tw = bbox[2] - bbox[0]
    th = bbox[3] - bbox[1]
    pill_w = max(27.0, round(tw + pad_x * 2, 1))
    # Center text visually inside pill
    tx = x + (pill_w - tw) / 2.0 - bbox[0]
    ty = y + (h - th) / 2.0 - bbox[1]
    text_d, _, _ = text_to_path(label, ROBOTO_BOLD, font_size, tx, ty)
    rect_d = rounded_rect_path(x, y, pill_w, h, 4.0)
    if filled:
        # Single evenOdd path so ContentFormatView's setTint() cuts out transparent text inside the tinted pill
        els = [
            f'    <path\n'
            f'        android:fillColor="#FFFFFFFF"\n'
            f'        android:fillType="evenOdd"\n'
            f'        android:pathData="{rect_d}{text_d}" />'
        ]
    else:
        # Outlined pill (1.6dp stroke) + solid white text
        stroke_rect = rounded_rect_path(x + 0.8, y + 0.8, pill_w - 1.6, h - 1.6, 3.4)
        els = [
            f'    <path\n'
            f'        android:pathData="{stroke_rect}"\n'
            f'        android:strokeColor="#FFFFFFFF"\n'
            f'        android:strokeWidth="1.6" />',
            f'    <path\n'
            f'        android:fillColor="#FFFFFFFF"\n'
            f'        android:pathData="{text_d}" />',
        ]
    return els, x + pill_w


def spatial_waves_group(x: float, size: float = 18.0) -> tuple[str, float]:
    scale = size / 24.0
    ty = (24.0 - size) / 2.0
    xml = (
        f'    <group\n'
        f'        android:translateX="{x:.2f}"\n'
        f'        android:translateY="{ty:.2f}"\n'
        f'        android:scaleX="{scale:.4f}"\n'
        f'        android:scaleY="{scale:.4f}">\n'
        f'        <path\n'
        f'            android:fillColor="#FFFFFFFF"\n'
        f'            android:pathData="{SPATIAL_DOT}" />\n'
        f'        <path\n'
        f'            android:pathData="{SPATIAL_WAVES}"\n'
        f'            android:strokeColor="#FFFFFFFF"\n'
        f'            android:strokeLineCap="round"\n'
        f'            android:strokeLineJoin="round"\n'
        f'            android:strokeWidth="2.0" />\n'
        f'    </group>'
    )
    return xml, x + size


def write_vector(filename: str, width: float, height: float, body_elements: list[str], comment: str) -> None:
    w_int = int(np.ceil(width))
    h_int = int(round(height))
    content = (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        f"<!-- {comment} -->\n"
        '<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
        f'    android:width="{w_int}dp"\n'
        f'    android:height="{h_int}dp"\n'
        f'    android:viewportWidth="{w_int}"\n'
        f'    android:viewportHeight="{h_int}">\n'
        + "\n".join(body_elements)
        + "\n</vector>\n"
    )
    (DRAWABLE_DIR / filename).write_text(content)


def main() -> None:
    with tempfile.TemporaryDirectory(prefix="car-fmt-icons-") as tmp_dir:
        work_dir = Path(tmp_dir)
        generate_subsonic_source_xml(work_dir)
        sources = {sid: (name, load_source_vector(sid, work_dir)) for sid, name in SERVICES}

    generated_names: list[str] = []

    # 1. Source-only large lockups: [Source Icon] <Service Name>
    for sid, (display_name, src) in sources.items():
        icon_xml, icon_right = render_source_group(src, target_x=1.0, max_w=19.0, max_h=19.0)
        text_x = round(icon_right + 5.5, 2)
        text_d, _, text_bbox = text_to_path(display_name, ROBOTO_REGULAR, 13.5, text_x, 16.8)
        total_w = text_bbox[2] + 1.5
        text_el = f'    <path\n        android:fillColor="#FFFFFFFF"\n        android:pathData="{text_d}" />'
        fname = f"ic_car_fmt_{sid}.xml"
        write_vector(
            fname,
            total_w,
            24,
            [icon_xml, text_el],
            f"AAOS / Android Auto Now Playing format icon: {display_name} (source only). Tintable.",
        )
        generated_names.append(fname[:-4])

    # 2. ExoPlayer composite lockups: [Source Icon] + [Quality Pill] (and Spatial Waves + ATMOS/SPATIAL)
    for sid in sorted(EXO_QUALITY_SOURCES):
        display_name, src = sources[sid]
        icon_xml, icon_right = render_source_group(src, target_x=1.0, max_w=19.0, max_h=19.0)
        pill_x = round(icon_right + 5.0, 2)

        for qual, label, filled in [
            ("hd", "HD", True),
            ("sd", "SD", False),
            ("ld", "LD", False),
        ]:
            pill_els, right = pill_elements(pill_x, label, filled=filled)
            fname = f"ic_car_fmt_{sid}_{qual}.xml"
            write_vector(
                fname,
                right + 1.0,
                24,
                [icon_xml, *pill_els],
                f"AAOS / Android Auto Now Playing format icon: {display_name} {label}. Tintable.",
            )
            generated_names.append(fname[:-4])

        # Atmos & Spatial
        waves_x = round(icon_right + 4.0, 2)
        waves_xml, waves_right = spatial_waves_group(waves_x, size=18.0)
        for qual, label in [("atmos", "ATMOS"), ("spatial", "SPATIAL")]:
            pill_els, right = pill_elements(round(waves_right + 3.5, 2), label, filled=False, pad_x=5.5)
            fname = f"ic_car_fmt_{sid}_{qual}.xml"
            write_vector(
                fname,
                right + 1.0,
                24,
                [icon_xml, waves_xml, *pill_els],
                f"AAOS / Android Auto Now Playing format icon: {display_name} {label}. Tintable.",
            )
            generated_names.append(fname[:-4])

    # 3. Quality-only fallbacks (unknown / null resolver)
    for qual, badge, filled, desc in [
        ("hd", "HD", True, "Lossless"),
        ("sd", "SD", False, "Standard"),
        ("ld", "LD", False, "Low"),
    ]:
        pill_els, right = pill_elements(1.0, badge, filled=filled)
        text_d, _, text_bbox = text_to_path(desc, ROBOTO_REGULAR, 13.5, round(right + 5.5, 2), 16.8)
        text_el = f'    <path\n        android:fillColor="#FFFFFFFF"\n        android:pathData="{text_d}" />'
        fname = f"ic_car_fmt_quality_{qual}.xml"
        write_vector(
            fname,
            text_bbox[2] + 1.5,
            24,
            [*pill_els, text_el],
            f"AAOS / Android Auto Now Playing format icon: {badge} {desc} (quality only). Tintable.",
        )
        generated_names.append(fname[:-4])

        # Small 24x24 pill centered
        small_els, sright = pill_elements(0.0, badge, filled=filled, y=4.0, h=16.0, font_size=9.5, pad_x=4.5)
        shift_x = (24.0 - sright) / 2.0
        small_els, _ = pill_elements(shift_x, badge, filled=filled, y=4.0, h=16.0, font_size=9.5, pad_x=4.5)
        sfname = f"ic_car_fmt_small_{qual}.xml"
        write_vector(
            sfname,
            24,
            24,
            small_els,
            f"AAOS / Android Auto Now Playing small format icon: {badge}. Tintable.",
        )
        generated_names.append(sfname[:-4])

    # 4. Update res/raw/keep.xml
    keep_items = (
        ["ic_car_spatial_audio_large", "ic_car_spatial_audio_small"]
        + [f"ic_auto_source_{sid}" for sid, _ in SERVICES]
        + sorted(generated_names)
    )
    keep_attr = ",".join(f"@drawable/{n}" for n in keep_items)
    KEEP_XML.write_text(
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!--\n"
        "    Drawables referenced by android.resource://<pkg>/drawable/<name> URI strings\n"
        "    in MediaMetadata extras / browse items (Android Auto & AAOS Media Center).\n"
        "    Keep them explicitly so isShrinkResources = true in release/automotiveRelease\n"
        "    builds cannot strip them.\n"
        "-->\n"
        '<resources xmlns:tools="http://schemas.android.com/tools"\n'
        f'    tools:keep="{keep_attr}" />\n'
    )
    print(f"Generated {len(generated_names)} ic_car_fmt_* drawables + ic_auto_source_subsonic.xml; updated keep.xml ({len(keep_items)} drawables)")


if __name__ == "__main__":
    main()
