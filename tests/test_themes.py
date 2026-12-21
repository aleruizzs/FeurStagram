"""WCAG 2.1 contrast and Java/Kotlin parity tests for FeurStagram Themes."""

from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parent.parent
THEMES_JAVA = ROOT / "extensions/extension/src/main/java/com/feurstagram/extension/Themes.java"
PALETTE_KT = ROOT / "patches/src/main/kotlin/com/feurstagram/patches/theme/ThemePaletteSpec.kt"

PALETTE_FIELDS = (
    "bgPrimary",
    "bgElevated",
    "bgSecondary",
    "bgContainerHigh",
    "textPrimary",
    "textSecondary",
    "accentFill",
    "onAccent",
    "accentText",
    "accentSafeWhite",
    "divider",
    "outline",
)

AMOLED_SURFACE_OVERRIDES = {
    "bgPrimary": "#FF000000",
    "bgElevated": "#FF0D0D0D",
    "bgSecondary": "#FF1A1A1A",
    "bgContainerHigh": "#FF282828",
    "divider": "#FF222222",
    "outline": "#FF5C5C5C",
}


def relative_luminance(argb_hex: str) -> float:
    h = argb_hex.lstrip("#")
    if len(h) == 8:
        h = h[2:]
    r, g, b = (int(h[i : i + 2], 16) / 255.0 for i in (0, 2, 4))

    def lin(c: float) -> float:
        return c / 12.92 if c <= 0.04045 else ((c + 0.055) / 1.055) ** 2.4

    return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b)


def contrast_ratio(c1: str, c2: str) -> float:
    l1, l2 = sorted((relative_luminance(c1), relative_luminance(c2)))
    return (l2 + 0.05) / (l1 + 0.05)


def parse_java_presets() -> dict:
    src = THEMES_JAVA.read_text(encoding="utf-8")
    preset_re = re.compile(
        r'new Preset\(\s*PRESET_(\w+),\s*"([^"]+)",\s*"([^"]+)",\s*'
        r'(0x[0-9A-Fa-f]{8}),\s*(0x[0-9A-Fa-f]{8}),\s*'
        r'new Palette\(([^)]+)\),\s*'
        r'new Palette\(([^)]+)\),\s*'
        r'new Palette\(([^)]+)\),\s*'
        r'(0x[0-9A-Fa-f]{8}),\s*(0x[0-9A-Fa-f]{8}),\s*'
        r'(0x[0-9A-Fa-f]{8}),\s*(0x[0-9A-Fa-f]{8}),\s*'
        r'new int\[\]\{([^}]+)\}\s*\)',
        re.S,
    )
    presets = {}
    for m in preset_re.finditer(src):
        key = m.group(1).lower()
        dark_hexes = ["#" + x[2:].upper() for x in re.findall(r"0x[0-9A-Fa-f]{8}", m.group(6))]
        vivid_hexes = ["#" + x[2:].upper() for x in re.findall(r"0x[0-9A-Fa-f]{8}", m.group(7))]
        light_hexes = ["#" + x[2:].upper() for x in re.findall(r"0x[0-9A-Fa-f]{8}", m.group(8))]
        ring_hexes = ["#" + x[2:].upper() for x in re.findall(r"0x[0-9A-Fa-f]{8}", m.group(13))]
        assert len(dark_hexes) == len(PALETTE_FIELDS), f"{key} dark field count mismatch"
        assert len(vivid_hexes) == len(PALETTE_FIELDS), f"{key} vividDark field count mismatch"
        assert len(light_hexes) == len(PALETTE_FIELDS), f"{key} light field count mismatch"
        assert len(ring_hexes) >= 2, f"{key} storyRing needs >= 2 stops"
        presets[key] = {
            "dark": dict(zip(PALETTE_FIELDS, dark_hexes)),
            "vividDark": dict(zip(PALETTE_FIELDS, vivid_hexes)),
            "light": dict(zip(PALETTE_FIELDS, light_hexes)),
            "dmBubbleStart": "#" + m.group(9)[2:].upper(),
            "dmBubbleEnd": "#" + m.group(10)[2:].upper(),
            "heartDark": "#" + m.group(11)[2:].upper(),
            "heartLight": "#" + m.group(12)[2:].upper(),
            "storyRing": ring_hexes,
        }
    return presets


def parse_kotlin_presets() -> dict:
    src = PALETTE_KT.read_text(encoding="utf-8")
    block_re = re.compile(
        r'ThemePresetSpec\(\s*id\s*=\s*"(\w+)".*?'
        r'dark\s*=\s*PaletteSpec\(([^)]+)\).*?'
        r'vividDark\s*=\s*PaletteSpec\(([^)]+)\).*?'
        r'light\s*=\s*PaletteSpec\(([^)]+)\).*?'
        r'heartDark\s*=\s*"(#[0-9A-Fa-f]{8})".*?'
        r'heartLight\s*=\s*"(#[0-9A-Fa-f]{8})"',
        re.S,
    )
    presets = {}
    for m in block_re.finditer(src):
        pid = m.group(1)
        parsed = []
        for p in (m.group(2), m.group(3), m.group(4)):
            fields = dict(re.findall(r'(\w+)\s*=\s*"(#[0-9A-Fa-f]{8})"', p))
            fields = {k: v.upper() for k, v in fields.items()}
            assert set(fields.keys()) == set(PALETTE_FIELDS), f"{pid} missing fields"
            parsed.append(fields)
        presets[pid] = {
            "dark": parsed[0],
            "vividDark": parsed[1],
            "light": parsed[2],
            "heartDark": m.group(5).upper(),
            "heartLight": m.group(6).upper(),
        }
    return presets


class ThemeContrastAndParityTests(unittest.TestCase):
    def test_java_and_kotlin_palettes_match_exactly(self):
        java_presets = parse_java_presets()
        kt_presets = parse_kotlin_presets()
        expected_ids = {"amoled", "purple", "gold", "pink", "green", "blue", "red"}
        self.assertEqual(set(kt_presets.keys()), expected_ids)
        self.assertEqual(set(java_presets.keys()), expected_ids | {"default"})

        for pid in expected_ids:
            for key in ("dark", "vividDark", "light", "heartDark", "heartLight"):
                self.assertEqual(
                    java_presets[pid][key],
                    kt_presets[pid][key],
                    f"{key} mismatch for {pid}",
                )

    def test_wcag_contrast_all_presets_dark_vivid_light_amoled(self):
        java_presets = parse_java_presets()
        for pid, data in java_presets.items():
            if pid == "default":
                continue
            variants = [
                ("dark", data["dark"]),
                ("light", data["light"]),
            ]
            if pid != "amoled":
                variants.append(("vivid", data["vividDark"]))
                amoled_dark = dict(data["dark"])
                amoled_dark.update(AMOLED_SURFACE_OVERRIDES)
                variants.append(("amoled", amoled_dark))

            for mode, p in variants:
                tag = f"{pid}/{mode}"
                # Primary text: WCAG AAA (>= 15:1 on bgPrimary, >= 14:1 on bgElevated)
                self.assertGreaterEqual(
                    contrast_ratio(p["textPrimary"], p["bgPrimary"]), 15.0, f"{tag} textPrimary/bgPrimary"
                )
                self.assertGreaterEqual(
                    contrast_ratio(p["textPrimary"], p["bgElevated"]), 14.0, f"{tag} textPrimary/bgElevated"
                )
                # Secondary text: WCAG AA+ (>= 5.5:1 even on secondary surface)
                self.assertGreaterEqual(
                    contrast_ratio(p["textSecondary"], p["bgPrimary"]), 6.5, f"{tag} textSecondary/bgPrimary"
                )
                self.assertGreaterEqual(
                    contrast_ratio(p["textSecondary"], p["bgSecondary"]), 5.5, f"{tag} textSecondary/bgSecondary"
                )
                # Accent links / mentions: WCAG AA+ (>= 4.8:1 on primary & elevated surfaces)
                self.assertGreaterEqual(
                    contrast_ratio(p["accentText"], p["bgPrimary"]), 5.0, f"{tag} accentText/bgPrimary"
                )
                self.assertGreaterEqual(
                    contrast_ratio(p["accentText"], p["bgElevated"]), 4.8, f"{tag} accentText/bgElevated"
                )
                # Filled buttons: WCAG AA+ (>= 4.8:1 onAccent over accentFill)
                self.assertGreaterEqual(
                    contrast_ratio(p["onAccent"], p["accentFill"]), 4.8, f"{tag} onAccent/accentFill"
                )
                # Legacy/Compose white-text accent buttons & badges: WCAG AA+ (>= 4.8:1 vs #FFFFFF)
                self.assertGreaterEqual(
                    contrast_ratio("#FFFFFFFF", p["accentSafeWhite"]), 4.8, f"{tag} white/accentSafeWhite"
                )

            # Default DM outgoing bubble gradient: >= 4.9:1 against #FFFFFF message text
            self.assertGreaterEqual(
                contrast_ratio("#FFFFFFFF", data["dmBubbleStart"]), 4.9, f"{pid} white/dmBubbleStart"
            )
            self.assertGreaterEqual(
                contrast_ratio("#FFFFFFFF", data["dmBubbleEnd"]), 4.9, f"{pid} white/dmBubbleEnd"
            )

            # Like heart graphical-object contrast (WCAG 1.4.11 >= 3.0:1, targeting >= 4.5:1 dark / >= 3.5:1 light)
            self.assertGreaterEqual(
                contrast_ratio(data["heartDark"], data["dark"]["bgPrimary"]), 4.5, f"{pid} heartDark/dark"
            )
            self.assertGreaterEqual(
                contrast_ratio(data["heartDark"], data["vividDark"]["bgPrimary"]), 4.5, f"{pid} heartDark/vivid"
            )
            self.assertGreaterEqual(
                contrast_ratio(data["heartLight"], data["light"]["bgPrimary"]), 3.5, f"{pid} heartLight/light"
            )

    def test_media_and_error_tokens_never_overridden(self):
        src = PALETTE_KT.read_text(encoding="utf-8")
        forbidden = (
            "on_media",
            "always_light",
            "always_dark",
            "error_or_destructive",
            "error_background",
            "close_friends",
            "media_background",
        )
        for token in forbidden:
            self.assertNotIn(f'"{token}"', src)
            self.assertNotIn(f"igds_color_{token}", src)


if __name__ == "__main__":
    unittest.main()
