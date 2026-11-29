"""FindIt LAN gateway with local open-vocabulary object detection."""

import base64
import binascii
import hmac
import io
import json
import logging
import os
import re
import socket
import time
from contextlib import asynccontextmanager
from ipaddress import ip_address
from pathlib import Path
from threading import BoundedSemaphore, Event, Lock, Thread
from typing import Literal

import cv2
import httpx
import numpy as np
from dotenv import load_dotenv
from fastapi import FastAPI, HTTPException, Request
from PIL import Image, ImageOps, UnidentifiedImageError
from pydantic import BaseModel, Field, ValidationError, model_validator
from starlette.concurrency import run_in_threadpool

load_dotenv(Path(__file__).with_name(".env"))
log = logging.getLogger("findit")
MAX_REQUEST_BYTES = 1_600_000
MAX_IMAGE_PIXELS = 16_000_000
JPEG_PREFIX = "data:image/jpeg;base64,"
MODEL_NAME = os.environ.get("FINDIT_MODEL", "yoloe-11m-seg.pt").strip() or "yoloe-11m-seg.pt"
MODEL_CONFIDENCE = float(os.environ.get("FINDIT_CONFIDENCE", "0.15"))
if not 0.0 <= MODEL_CONFIDENCE <= 1.0:
    raise ValueError("FINDIT_CONFIDENCE must be between 0 and 1.")
IMAGE_SIZE = max(320, min(1280, int(os.environ.get("FINDIT_IMAGE_SIZE", "768"))))
MIN_COLOR_COVERAGE = 0.06
WORKERS = BoundedSemaphore(1)
MODEL_LOCK = Lock()
ENROLLED_LOCK = Lock()
_model = None
_active_prompts: tuple | None = None
_openai_client = None
_openai_client_key: tuple[str, str] | None = None
_clahe = cv2.createCLAHE(clipLimit=2.0, tileGridSize=(8, 8))
_LOW_LIGHT_LUT = np.clip(((np.arange(256, dtype=np.float32) / 255.0) ** 0.72) * 255.0, 0, 255).astype(np.uint8)


def active_provider() -> str:
    mode = os.environ.get("FINDIT_PROVIDER", "auto").strip().lower() or "auto"
    if mode in {"local", "openai", "ollama"}:
        return mode
    if os.environ.get("OPENAI_API_KEY", "").strip():
        return "openai"
    if os.environ.get("FINDIT_OLLAMA_MODEL", "").strip():
        return "ollama"
    return "local"


def provider_ready() -> bool:
    provider = active_provider()
    if provider == "openai":
        return bool(os.environ.get("OPENAI_API_KEY", "").strip())
    if provider == "ollama":
        return bool(os.environ.get("FINDIT_OLLAMA_MODEL", "").strip())
    return True


class ScanInput(BaseModel):
    target: str = Field(min_length=1, max_length=100)
    frame: str
    enrolled_id: str | None = Field(default=None, max_length=120)


class EnrollInput(BaseModel):
    name: str = Field(min_length=1, max_length=100)
    frame: str
    box: list[float] | None = None


class SweepInput(BaseModel):
    frame: str
    room: str | None = Field(default=None, max_length=60)


class SweepItem(BaseModel):
    label: str
    x: float = Field(ge=0, le=1)
    y: float = Field(ge=0, le=1)
    box: list[float]
    confidence: float = Field(ge=0, le=1)
    context: str | None = None
    enrolled: bool = False


class SweepResult(BaseModel):
    status: Literal["ok", "unclear"]
    room: str | None = None
    items: list[SweepItem] = Field(default_factory=list)


class Observation(BaseModel):
    status: Literal["found", "not_found", "unclear"]
    x: float | None = Field(ge=0, le=1)
    y: float | None = Field(ge=0, le=1)
    context: str | None
    box: list[float] | None = None
    confidence: float | None = Field(default=None, ge=0, le=1)
    label: str | None = None

    @model_validator(mode="after")
    def check_location(self):
        if self.status == "found":
            if self.x is None or self.y is None:
                raise ValueError("A found observation needs both coordinates.")
            if self.box is not None:
                if len(self.box) != 4:
                    raise ValueError("Bounding box must have four coordinates.")
                x1, y1, x2, y2 = self.box
                if not (0.0 <= x1 < x2 <= 1.0 and 0.0 <= y1 < y2 <= 1.0):
                    raise ValueError("Bounding box coordinates must be normalized inside [0, 1].")
        if self.status != "found" and any(
            v is not None for v in (self.x, self.y, self.context, self.box, self.confidence, self.label)
        ):
            raise ValueError("Only a found observation may contain a location.")
        return self


COLORS = {
    "black": ("neutral", "black"), "white": ("neutral", "white"),
    "cream": ("neutral", "white"), "ivory": ("neutral", "white"),
    "gray": ("neutral", "gray"), "grey": ("neutral", "gray"),
    "silver": ("neutral", "gray"), "charcoal": ("neutral", "black"),
    "red": ("red", ""), "crimson": ("red", ""), "maroon": ("red", "dark"),
    "burgundy": ("red", "dark"), "orange": ("orange", ""),
    "yellow": ("yellow", ""), "gold": ("yellow", ""),
    "green": ("green", ""), "olive": ("green", "dark"),
    "blue": ("blue", ""), "navy": ("blue", "dark"),
    "purple": ("purple", ""), "violet": ("purple", ""),
    "pink": ("pink", ""), "magenta": ("pink", ""),
    "brown": ("brown", ""), "tan": ("tan", ""),
    "beige": ("tan", ""), "khaki": ("tan", ""),
    "teal": ("teal", ""), "cyan": ("teal", ""),
    "turquoise": ("teal", ""),
}

COLOR_MODIFIERS = {"dark", "light", "bright", "pale"}
STOP_WORDS = {"a", "an", "the", "my", "and", "please"}

PROMPT_ALIASES = {
    "key": ("keys", "keychain"),
    "keys": ("key", "keychain"),
    "glasses": ("eyeglasses", "spectacles", "sunglasses"),
    "sunglasses": ("glasses", "eyeglasses"),
    "wallet": ("purse", "billfold", "cardholder"),
    "purse": ("wallet", "handbag"),
    "mug": ("cup", "coffee mug"),
    "cup": ("mug", "tumbler"),
    "phone": ("cell phone", "smartphone"),
    "cell phone": ("mobile phone", "smartphone"),
    "remote": ("remote control", "tv remote"),
    "tv remote": ("remote control", "remote"),
    "earbuds": ("earphones", "headphones", "airpods"),
    "airpods": ("earbuds", "earphones"),
    "headphones": ("earphones", "headset"),
    "charger": ("charging cable", "power adapter", "usb cable"),
    "cable": ("charging cable", "cord"),
    "bottle": ("water bottle", "flask"),
    "water bottle": ("bottle", "thermos"),
    "watch": ("wristwatch", "smartwatch"),
    "cane": ("walking stick", "white cane"),
    "pill bottle": ("medicine bottle", "medication"),
    "medicine": ("pill bottle", "medicine bottle"),
    "backpack": ("bag", "rucksack"),
    "bag": ("handbag", "tote bag", "backpack"),
    "laptop": ("notebook computer", "computer"),
    "tablet": ("ipad",),
    "shoe": ("shoes", "sneaker"),
    "shoes": ("shoe", "sneakers"),
    "hat": ("cap", "beanie"),
    "coat": ("jacket",),
    "jacket": ("coat",),
    "card": ("id card", "credit card"),
    "umbrella": ("parasol",),
}

SURFACE_ANCHORS = {
    "desk": "desk",
    "nightstand": "nightstand",
    "counter": "counter",
    "kitchen counter": "counter",
    "shelf": "shelf",
    "bookshelf": "shelf",
    "couch": "couch",
    "sofa": "couch",
    "bed": "bed",
    "chair": "chair",
    "table": "table",
    "floor": "floor",
}

LANDMARK_ANCHORS = (
    "laptop", "keyboard", "monitor", "tv", "lamp",
    "sink", "microwave", "door", "window", "mug", "book",
)

SWEEP_OBJECTS = (
    "keys", "keychain", "wallet", "purse", "glasses", "sunglasses",
    "phone", "mug", "cup", "water bottle", "remote control", "earbuds",
    "headphones", "charger", "watch", "pill bottle", "cane",
    "backpack", "handbag", "laptop", "tablet", "book", "hat",
    "coat", "shoe", "umbrella", "id card",
)

HUE_RANGES = {
    "orange": (12.0, 38.0),
    "yellow": (38.0, 68.0),
    "green": (68.0, 165.0),
    "teal": (165.0, 195.0),
    "blue": (195.0, 260.0),
    "purple": (260.0, 300.0),
    "pink": (300.0, 348.0),
    "brown": (8.0, 40.0),
    "tan": (22.0, 65.0),
}


def parse_target(target: str) -> tuple[str | None, tuple[str, str] | None]:
    words = re.findall(r"[a-z]+", target.lower())
    color: tuple[str, str] | None = None
    object_words: list[str] = []
    index = 0
    while index < len(words):
        word = words[index]
        if (
            color is None
            and word in COLOR_MODIFIERS
            and index + 1 < len(words)
            and words[index + 1] in COLORS
        ):
            base_name, base_shade = COLORS[words[index + 1]]
            shade = base_shade or ("dark" if word == "dark" else "light" if word in {"light", "pale"} else "")
            color = (base_name, shade)
            index += 2
            continue
        if color is None and word in COLORS:
            color = COLORS[word]
            index += 1
            continue
        if word in STOP_WORDS or word in COLORS:
            index += 1
            continue
        object_words.append(word)
        index += 1
    return (" ".join(object_words) or None), color


def target_color(target: str) -> tuple[str, str] | None:
    return parse_target(target)[1]


def target_prompt(target: str) -> str | None:
    return parse_target(target)[0]


def detection_prompts(target: str) -> list[str]:
    prompt, _ = parse_target(target)
    if prompt is None:
        return []
    prompts = [prompt]
    full_description = " ".join(
        word for word in re.findall(r"[a-z]+", target.lower()) if word not in STOP_WORDS
    )
    if full_description and full_description != prompt:
        prompts.append(full_description)
    for name, aliases in PROMPT_ALIASES.items():
        if prompt == name or prompt.endswith(" " + name):
            prompts.extend(aliases)
    return list(dict.fromkeys(prompts))


def _color_mask(hsv: np.ndarray, color: tuple[str, str]) -> np.ndarray:
    name, shade = color
    h = hsv[..., 0].astype(np.float32) * (360.0 / 256.0)
    s = hsv[..., 1]
    v = hsv[..., 2]
    if name == "neutral":
        if shade == "black":
            return (v <= 82) & (s <= 150)
        if shade == "white":
            return (v >= 195) & (s <= 70)
        return (v >= 70) & (v <= 210) & (s <= 70)

    if name == "red":
        hue_match = (h <= 14.0) | (h >= 346.0)
    else:
        lo, hi = HUE_RANGES[name]
        hue_match = (h >= lo) & (h <= hi)

    if name in {"brown", "tan"}:
        return hue_match & (s >= 35) & (v >= 35) & (v <= 195)
    if shade == "dark":
        return hue_match & (s >= 45) & (v >= 25) & (v <= 160)
    if shade == "light":
        return hue_match & (s >= 35) & (v >= 110)
    return hue_match & (s >= 60) & (v >= 50)


def color_coverage(
    image: Image.Image,
    box: list[float],
    color: tuple[str, str],
    polygon: np.ndarray | None = None,
) -> float:
    width, height = image.size
    x1 = max(0, min(width - 1, int(box[0])))
    y1 = max(0, min(height - 1, int(box[1])))
    x2 = max(x1 + 1, min(width, int(box[2] + 1)))
    y2 = max(y1 + 1, min(height, int(box[3] + 1)))
    crop = image.crop((x1, y1, x2, y2))
    crop.thumbnail((96, 96))
    hsv = np.asarray(crop.convert("HSV"), dtype=np.uint8)
    if hsv.size == 0:
        return 0.0
    mask = _color_mask(hsv, color)
    ch, cw = mask.shape
    if polygon is not None and len(polygon) >= 3:
        pts = np.asarray(polygon, dtype=np.float32).copy()
        pts[:, 0] = (pts[:, 0] - x1) * (cw / max(1.0, float(x2 - x1)))
        pts[:, 1] = (pts[:, 1] - y1) * (ch / max(1.0, float(y2 - y1)))
        seg_mask = np.zeros((ch, cw), dtype=np.uint8)
        cv2.fillPoly(seg_mask, [np.round(pts).astype(np.int32)], 1)
        if int(seg_mask.sum()) >= 16:
            return float(mask[seg_mask > 0].mean())

    full_cov = float(mask.mean())
    if ch >= 5 and cw >= 5:
        y_pad = max(1, ch // 5)
        x_pad = max(1, cw // 5)
        inner = mask[y_pad:ch - y_pad, x_pad:cw - x_pad]
        if inner.size > 0:
            return 0.30 * full_cov + 0.70 * float(inner.mean())
    return full_cov


def get_model():
    global _model
    with MODEL_LOCK:
        if _model is None:
            if "yoloe" in MODEL_NAME.lower():
                from ultralytics import YOLOE
                _model = YOLOE(MODEL_NAME)
            else:
                from ultralytics import YOLOWorld
                _model = YOLOWorld(MODEL_NAME)
        return _model


def _is_yoloe_model(model) -> bool:
    try:
        from ultralytics import YOLOE
        return isinstance(model, YOLOE)
    except Exception:
        return False


def set_model_prompts(model, prompts: list[str]) -> None:
    global _active_prompts
    key = tuple(prompts)
    if _active_prompts != key:
        model.set_classes(list(key))
        _active_prompts = key


def set_model_embeddings(model, names: list[str], embeddings, sig: str) -> None:
    global _active_prompts
    key = ("emb", tuple(names), sig)
    if _active_prompts != key:
        model.set_classes(list(names), embeddings)
        _active_prompts = key


def _enrolled_dir() -> Path:
    configured = os.environ.get("FINDIT_ENROLLED_DIR", "").strip()
    return Path(configured) if configured else Path(__file__).with_name("enrolled")


def _normalize_enrolled_name(name: str) -> str:
    words = [w for w in re.findall(r"[a-z0-9]+", name.lower()) if w not in STOP_WORDS]
    return " ".join(words)


def _slugify_id(name: str) -> str:
    norm = _normalize_enrolled_name(name) or name.lower().strip()
    return re.sub(r"[^a-z0-9]+", "-", norm).strip("-")[:64] or "item"


def _load_enrolled_file(path: Path) -> dict | None:
    try:
        with np.load(path, allow_pickle=False) as data:
            return {
                "id": str(data["id"].item()),
                "name": str(data["name"].item()),
                "normalized_name": str(data["normalized_name"].item()),
                "box": [float(v) for v in data["box"].tolist()],
                "vpe": data["vpe"].astype(np.float32) if "vpe" in data.files else np.zeros((0,), dtype=np.float32),
                "created_at": int(data["created_at"].item()),
            }
    except Exception:
        log.warning("Could not read enrolled item file %s.", path)
        return None


def list_enrolled() -> list[dict]:
    directory = _enrolled_dir()
    with ENROLLED_LOCK:
        if not directory.is_dir():
            return []
        items = []
        for path in sorted(directory.glob("*.npz")):
            loaded = _load_enrolled_file(path)
            if loaded is not None:
                items.append(loaded)
        items.sort(key=lambda item: item["created_at"], reverse=True)
        return items


def _match_enrolled(target: str, enrolled_id: str | None = None) -> dict | None:
    items = list_enrolled()
    if not items:
        return None
    if enrolled_id:
        for item in items:
            if item["id"] == enrolled_id:
                return item
    norm = _normalize_enrolled_name(target)
    if norm:
        for item in items:
            if item["normalized_name"] == norm:
                return item
    prompt, _ = parse_target(target)
    if prompt:
        for item in items:
            item_prompt, _ = parse_target(item["name"])
            if item["normalized_name"] == prompt or (item_prompt and item_prompt == prompt):
                return item
    return None


def delete_enrolled(item_id: str) -> bool:
    safe_id = re.sub(r"[^a-z0-9-]+", "", item_id.lower())
    if not safe_id:
        return False
    directory = _enrolled_dir()
    with ENROLLED_LOCK:
        target_path = directory / f"{safe_id}.npz"
        if not target_path.is_file():
            return False
        target_path.unlink()
        return True


def _extract_visual_pe(model, image: Image.Image, box: list[float]) -> np.ndarray:
    if not _is_yoloe_model(model):
        return np.zeros((0,), dtype=np.float32)
    import torch
    from ultralytics.models.yolo.yoloe.predict import YOLOEVPDetectPredictor, YOLOEVPSegPredictor

    width, height = image.size
    px_box = np.array(
        [[box[0] * width, box[1] * height, box[2] * width, box[3] * height]],
        dtype=np.float32,
    )
    predictor_cls = YOLOEVPSegPredictor if getattr(model.model, "task", "") == "segment" else YOLOEVPDetectPredictor
    predictor = predictor_cls(
        overrides={
            "task": getattr(model.model, "task", "detect"),
            "mode": "predict",
            "imgsz": IMAGE_SIZE,
            "verbose": False,
        }
    )
    predictor.set_prompts({"bboxes": px_box, "cls": np.array([0], dtype=np.int64)})
    predictor.setup_model(model.model, verbose=False)
    vpe = predictor.get_vpe(image)
    model.predictor = None
    if isinstance(vpe, torch.Tensor):
        return vpe.detach().cpu().float().numpy()
    return np.zeros((0,), dtype=np.float32)


def enroll_item(name: str, frame: str, box: list[float] | None = None) -> dict:
    clean_name = " ".join(name.split())
    if not clean_name:
        raise HTTPException(400, "Enter an object name to enroll.")
    norm = _normalize_enrolled_name(clean_name)
    if not norm or target_prompt(clean_name) is None:
        raise HTTPException(400, "Include an object name, such as 'black wallet'.")
    image, unclear = prepare_jpeg(frame)
    if unclear:
        raise HTTPException(400, "Hold steady under clear lighting to capture a reference photo.")

    norm_box: list[float] | None = None
    if box is not None:
        if len(box) != 4:
            raise HTTPException(400, "Reference box must contain four coordinates.")
        x1, y1, x2, y2 = [max(0.0, min(1.0, float(v))) for v in box]
        if x2 - x1 < 0.02 or y2 - y1 < 0.02:
            raise HTTPException(400, "Reference box is too small.")
        norm_box = [x1, y1, x2, y2]

    vpe = np.zeros((0,), dtype=np.float32)
    if active_provider() == "local":
        detect_image = _enhance_low_light(image)
        if norm_box is None:
            obs = _detect_local_observation(detect_image, clean_name)
            if obs.status != "found":
                plain_name = target_prompt(clean_name)
                if plain_name and plain_name != clean_name:
                    obs = _detect_local_observation(detect_image, plain_name)
            if obs.status == "found" and obs.box is not None:
                norm_box = obs.box
        if norm_box is None:
            norm_box = [0.18, 0.18, 0.82, 0.82]
        model = get_model()
        with MODEL_LOCK:
            vpe = _extract_visual_pe(model, detect_image, norm_box)
    elif norm_box is None:
        norm_box = [0.18, 0.18, 0.82, 0.82]

    item_id = _slugify_id(clean_name)
    created_at = int(time.time() * 1000)
    directory = _enrolled_dir()
    with ENROLLED_LOCK:
        directory.mkdir(parents=True, exist_ok=True)
        final_path = directory / f"{item_id}.npz"
        tmp_path = directory / f".{item_id}.{os.getpid()}.tmp.npz"
        np.savez_compressed(
            tmp_path,
            id=np.asarray(item_id),
            name=np.asarray(clean_name),
            normalized_name=np.asarray(norm),
            box=np.asarray(norm_box, dtype=np.float32),
            vpe=vpe.astype(np.float32),
            created_at=np.asarray(created_at, dtype=np.int64),
        )
        os.replace(tmp_path, final_path)

    return {
        "status": "enrolled",
        "id": item_id,
        "name": clean_name,
        "box": [round(v, 4) for v in norm_box],
        "has_visual_prompt": bool(vpe.size > 0),
        "created_at": created_at,
    }


def warmup_model() -> None:
    model = get_model()
    with MODEL_LOCK:
        set_model_prompts(model, ["object"])
        dummy = Image.new("RGB", (64, 64), "gray")
        model.predict(dummy, imgsz=64, conf=0.5, verbose=False)


def _box_iou(a: list[float], b: list[float]) -> float:
    ix1 = max(a[0], b[0])
    iy1 = max(a[1], b[1])
    ix2 = min(a[2], b[2])
    iy2 = min(a[3], b[3])
    if ix2 <= ix1 or iy2 <= iy1:
        return 0.0
    inter = (ix2 - ix1) * (iy2 - iy1)
    area_a = max(1e-6, (a[2] - a[0]) * (a[3] - a[1]))
    area_b = max(1e-6, (b[2] - b[0]) * (b[3] - b[1]))
    return inter / (area_a + area_b - inter)


def _describe_context(
    target_box: list[float],
    anchors: list[tuple[str, list[float], float]],
    width: int,
    height: int,
) -> str | None:
    if not anchors:
        return None
    cx = (target_box[0] + target_box[2]) / 2.0
    cy = (target_box[1] + target_box[3]) / 2.0
    t_area = max(1.0, (target_box[2] - target_box[0]) * (target_box[3] - target_box[1]))

    best_surface: tuple[float, str] | None = None
    best_landmark: tuple[float, str] | None = None

    for label, abox, conf in anchors:
        if conf < 0.25 or _box_iou(target_box, abox) > 0.72:
            continue
        aw = max(1.0, abox[2] - abox[0])
        ah = max(1.0, abox[3] - abox[1])
        a_area = aw * ah
        if label in SURFACE_ANCHORS:
            surface_name = SURFACE_ANCHORS[label]
            horiz_ok = (abox[0] - 0.05 * aw) <= cx <= (abox[2] + 0.05 * aw)
            vert_ok = (abox[1] - 0.15 * ah) <= cy <= (abox[3] + 0.05 * ah)
            if horiz_ok and vert_ok and a_area >= t_area * 1.8:
                specificity = 1.15 if surface_name not in {"table", "floor"} else 1.0
                rank = conf * specificity
                if best_surface is None or rank > best_surface[0]:
                    best_surface = (rank, f"on the {surface_name}")
        else:
            acx = (abox[0] + abox[2]) / 2.0
            acy = (abox[1] + abox[3]) / 2.0
            dist = (((cx - acx) / width) ** 2 + ((cy - acy) / height) ** 2) ** 0.5
            if dist <= 0.35:
                rank = conf / max(0.08, dist)
                if best_landmark is None or rank > best_landmark[0]:
                    best_landmark = (rank, f"by the {label}")

    if best_surface is not None:
        return best_surface[1]
    if best_landmark is not None:
        return best_landmark[1]
    return None


def _enhance_low_light(image: Image.Image) -> Image.Image:
    rgb = np.asarray(image, dtype=np.uint8)
    ycrcb = cv2.cvtColor(rgb, cv2.COLOR_RGB2YCrCb)
    y_channel = ycrcb[..., 0]
    if float(y_channel.mean()) >= 85.0:
        return image
    lifted = cv2.LUT(y_channel, _LOW_LIGHT_LUT)
    ycrcb[..., 0] = _clahe.apply(lifted)
    enhanced = cv2.cvtColor(ycrcb, cv2.COLOR_YCrCb2RGB)
    return Image.fromarray(enhanced)


def _detect_local_observation(
    image: Image.Image,
    target: str,
    enrolled_item: dict | None = None,
) -> Observation:
    prompts = detection_prompts(target)
    if not prompts and enrolled_item is not None:
        prompts = [enrolled_item["name"]]
    if not prompts:
        raise HTTPException(400, "Include an object name, such as 'wallet' or 'red mug'.")
    color = target_color(target)

    prompt_set = {p.lower() for p in prompts}
    anchor_prompts = [
        name for name in (*SURFACE_ANCHORS.keys(), *LANDMARK_ANCHORS)
        if name not in prompt_set
    ]

    detect_image = _enhance_low_light(image)
    model = get_model()
    use_visual = (
        enrolled_item is not None
        and isinstance(enrolled_item.get("vpe"), np.ndarray)
        and enrolled_item["vpe"].ndim == 3
        and enrolled_item["vpe"].shape[0] == 1
        and _is_yoloe_model(model)
    )

    if use_visual:
        import torch

        visual_label = f"enrolled:{enrolled_item['id']}"
        text_prompts = prompts + anchor_prompts
        all_prompts = [visual_label] + text_prompts
        target_count = 1 + len(prompts)
        with MODEL_LOCK:
            vpe_tensor = torch.from_numpy(enrolled_item["vpe"]).to(
                device=next(model.model.parameters()).device,
                dtype=next(model.model.parameters()).dtype,
            )
            tpe_tensor = model.get_text_pe(text_prompts).to(device=vpe_tensor.device, dtype=vpe_tensor.dtype)
            combo = torch.cat([vpe_tensor, tpe_tensor], dim=1)
            set_model_embeddings(model, all_prompts, combo, f"{enrolled_item['id']}:{enrolled_item['created_at']}:{','.join(prompts)}")
            results = model.predict(detect_image, imgsz=IMAGE_SIZE, conf=MODEL_CONFIDENCE, verbose=False)
    else:
        all_prompts = prompts + anchor_prompts
        target_count = len(prompts)
        with MODEL_LOCK:
            set_model_prompts(model, all_prompts)
            results = model.predict(detect_image, imgsz=IMAGE_SIZE, conf=MODEL_CONFIDENCE, verbose=False)

    if not results or results[0].boxes is None:
        return Observation(status="not_found", x=None, y=None, context=None)

    best_score = 0.0
    best_conf = 0.0
    best_box: list[float] | None = None
    anchors: list[tuple[str, list[float], float]] = []
    width, height = image.size
    frame_area = float(max(1, width * height))

    masks = getattr(results[0], "masks", None)
    polygons = getattr(masks, "xy", None) if masks is not None else None

    for idx, detection in enumerate(results[0].boxes):
        cls_id = int(detection.cls[0].detach().cpu().item()) if detection.cls is not None else 0
        box = detection.xyxy[0].detach().cpu().tolist()
        confidence = float(detection.conf[0].detach().cpu().item())
        if cls_id >= target_count:
            if cls_id < len(all_prompts):
                anchors.append((all_prompts[cls_id], box, confidence))
            continue

        box_area = max(0.0, (box[2] - box[0]) * (box[3] - box[1]))
        if box_area / frame_area < 0.0003 and confidence < 0.30:
            continue

        polygon = polygons[idx] if polygons is not None and idx < len(polygons) else None
        coverage = color_coverage(image, box, color, polygon=polygon) if color is not None else 1.0
        if color is not None and coverage < MIN_COLOR_COVERAGE:
            continue
        if use_visual:
            prompt_weight = 1.12 if cls_id == 0 else (1.0 if cls_id <= 2 else 0.94)
        else:
            prompt_weight = 1.0 if cls_id <= 1 else 0.94
        score = confidence * prompt_weight * (0.60 + 0.40 * coverage if color is not None else 1.0)
        if score > best_score:
            best_score = score
            best_conf = confidence
            best_box = box

    if best_box is None:
        return Observation(status="not_found", x=None, y=None, context=None)
    x1 = max(0.0, min(1.0, best_box[0] / width))
    y1 = max(0.0, min(1.0, best_box[1] / height))
    x2 = max(0.0, min(1.0, best_box[2] / width))
    y2 = max(0.0, min(1.0, best_box[3] / height))
    if x2 <= x1:
        x2 = min(1.0, x1 + 0.001)
        if x2 <= x1:
            x1 = max(0.0, x2 - 0.001)
    if y2 <= y1:
        y2 = min(1.0, y1 + 0.001)
        if y2 <= y1:
            y1 = max(0.0, y2 - 0.001)
    cx = max(0.0, min(1.0, (x1 + x2) / 2.0))
    cy = max(0.0, min(1.0, (y1 + y2) / 2.0))
    context = _describe_context(best_box, anchors, width, height)
    display_label = enrolled_item["name"] if enrolled_item is not None else (target_prompt(target) or target)
    return Observation(
        status="found",
        x=cx,
        y=cy,
        context=context,
        box=[round(x1, 4), round(y1, 4), round(x2, 4), round(y2, 4)],
        confidence=round(max(0.0, min(1.0, best_conf)), 3),
        label=display_label[:60],
    )


def find_object(image: Image.Image, target: str) -> tuple[float, float, str | None] | None:
    obs = _detect_local_observation(image, target)
    if obs.status != "found":
        return None
    return obs.x, obs.y, obs.context


_ORIG_FIND_OBJECT = find_object


def sweep_local(image: Image.Image, room: str | None = None) -> SweepResult:
    enrolled_items = list_enrolled()
    detect_image = _enhance_low_light(image)
    model = get_model()
    is_yoloe = _is_yoloe_model(model)

    visual_items = [
        item for item in enrolled_items
        if is_yoloe and isinstance(item.get("vpe"), np.ndarray) and item["vpe"].ndim == 3 and item["vpe"].shape[0] == 1
    ]
    anchor_list = [a for a in (*SURFACE_ANCHORS.keys(), *LANDMARK_ANCHORS) if a not in SWEEP_OBJECTS]
    object_prompts = list(SWEEP_OBJECTS)
    visual_count = len(visual_items)
    target_count = visual_count + len(object_prompts)

    if visual_items:
        import torch

        visual_names = [f"enrolled:{item['id']}" for item in visual_items]
        text_prompts = object_prompts + anchor_list
        all_names = visual_names + text_prompts
        sig = "sweep:" + ",".join(f"{it['id']}@{it['created_at']}" for it in visual_items)
        with MODEL_LOCK:
            device = next(model.model.parameters()).device
            dtype = next(model.model.parameters()).dtype
            vpe_tensors = [torch.from_numpy(item["vpe"]).to(device=device, dtype=dtype) for item in visual_items]
            tpe_tensor = model.get_text_pe(text_prompts).to(device=device, dtype=dtype)
            combo = torch.cat([*vpe_tensors, tpe_tensor], dim=1)
            set_model_embeddings(model, all_names, combo, sig)
            results = model.predict(detect_image, imgsz=IMAGE_SIZE, conf=max(MODEL_CONFIDENCE, 0.22), verbose=False)
    else:
        all_names = object_prompts + anchor_list
        with MODEL_LOCK:
            set_model_prompts(model, all_names)
            results = model.predict(detect_image, imgsz=IMAGE_SIZE, conf=max(MODEL_CONFIDENCE, 0.22), verbose=False)

    if not results or results[0].boxes is None:
        return SweepResult(status="ok", room=room, items=[])

    width, height = image.size
    frame_area = float(max(1, width * height))
    candidates: list[tuple[float, str, list[float], bool]] = []
    anchors: list[tuple[str, list[float], float]] = []

    for detection in results[0].boxes:
        cls_id = int(detection.cls[0].detach().cpu().item()) if detection.cls is not None else 0
        box = detection.xyxy[0].detach().cpu().tolist()
        confidence = float(detection.conf[0].detach().cpu().item())
        if cls_id >= target_count:
            if cls_id < len(all_names):
                anchors.append((all_names[cls_id], box, confidence))
            continue
        box_area = max(0.0, (box[2] - box[0]) * (box[3] - box[1]))
        if box_area / frame_area < 0.0005 and confidence < 0.30:
            continue
        if cls_id < visual_count:
            label = visual_items[cls_id]["name"]
            enrolled_flag = True
        else:
            label = all_names[cls_id]
            enrolled_flag = False
            if label in {"mug", "book", "laptop"}:
                anchors.append((label, box, confidence))
        candidates.append((confidence, label, box, enrolled_flag))

    # Class-agnostic NMS so synonym prompts (e.g. mug/cup, wallet/purse) don't duplicate one object.
    candidates.sort(key=lambda c: (c[3], c[0]), reverse=True)
    kept: list[tuple[float, str, list[float], bool]] = []
    for cand in candidates:
        if any(_box_iou(cand[2], prev[2]) > 0.55 for prev in kept):
            continue
        kept.append(cand)

    items: list[SweepItem] = []
    for conf, label, box, enrolled_flag in kept[:15]:
        x1 = max(0.0, min(1.0, box[0] / width))
        y1 = max(0.0, min(1.0, box[1] / height))
        x2 = max(0.0, min(1.0, box[2] / width))
        y2 = max(0.0, min(1.0, box[3] / height))
        if x2 <= x1 or y2 <= y1:
            continue
        ctx = _describe_context(box, anchors, width, height)
        items.append(
            SweepItem(
                label=label,
                x=round((x1 + x2) / 2.0, 4),
                y=round((y1 + y2) / 2.0, 4),
                box=[round(x1, 4), round(y1, 4), round(x2, 4), round(y2, 4)],
                confidence=round(max(0.0, min(1.0, conf)), 3),
                context=ctx,
                enrolled=enrolled_flag,
            )
        )
    return SweepResult(status="ok", room=room, items=items)


def local_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as probe:
            probe.connect(("192.0.2.1", 80))
            primary = probe.getsockname()[0]
            addr = ip_address(primary)
            if addr.is_private and not addr.is_loopback and not addr.is_link_local:
                ips.append(primary)
    except OSError:
        pass
    try:
        for entry in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET, socket.SOCK_STREAM):
            host = entry[4][0]
            addr = ip_address(host)
            if addr.is_private and not addr.is_loopback and not addr.is_link_local and host not in ips:
                ips.append(host)
    except OSError:
        pass
    return ips


DISCOVERY_PORT = 8766
DISCOVERY_QUERY = b"FINDIT_DISCOVER_V1"


def start_udp_discovery(http_port: int) -> tuple[Event, Thread] | None:
    hostname = re.sub(r"[^a-z0-9-]+", "-", socket.gethostname().lower()).strip("-")[:63] or "findit-host"
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    try:
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
    except OSError:
        sock.close()
        log.warning("Could not bind UDP discovery port %d; continuing without UDP discovery.", DISCOVERY_PORT)
        return None
    sock.settimeout(0.5)
    stop_event = Event()
    payload = json.dumps({"service": "findit", "port": http_port, "host": hostname}).encode("utf-8")

    def serve():
        try:
            while not stop_event.is_set():
                try:
                    data, addr = sock.recvfrom(256)
                except TimeoutError:
                    continue
                except OSError:
                    break
                if data.strip() == DISCOVERY_QUERY:
                    try:
                        sender = ip_address(addr[0])
                        if sender.is_private or sender.is_loopback or sender.is_link_local:
                            sock.sendto(payload, addr)
                    except (ValueError, OSError):
                        pass
        finally:
            sock.close()

    thread = Thread(target=serve, name="findit-udp-discovery", daemon=True)
    thread.start()
    log.info("FindIt UDP Wi-Fi discovery is active on port %d (HTTP %d).", DISCOVERY_PORT, http_port)
    return stop_event, thread


def register_lan_service(port: int):
    try:
        from zeroconf import IPVersion, ServiceInfo, Zeroconf
    except ImportError:
        return None

    addresses = [socket.inet_aton(host) for host in local_lan_ips()]
    if not addresses:
        log.warning("No private IPv4 address is available for FindIt mDNS discovery.")
        return None

    hostname = re.sub(r"[^a-z0-9-]+", "-", socket.gethostname().lower()).strip("-")[:63]
    hostname = hostname or "findit-host"
    zeroconf = Zeroconf(ip_version=IPVersion.V4Only)
    service = ServiceInfo(
        "_findit._tcp.local.",
        f"FindIt on {hostname}._findit._tcp.local.",
        addresses=addresses,
        port=port,
        properties={"version": "2", "host": hostname},
        server=f"{hostname}.local.",
    )
    try:
        zeroconf.register_service(service, allow_name_change=True)
    except Exception:
        zeroconf.close()
        raise
    log.info("FindIt mDNS Wi-Fi discovery is active on port %d.", port)
    return zeroconf, service


def prepare_jpeg(data_url: str) -> tuple[Image.Image, bool]:
    if not data_url.startswith(JPEG_PREFIX):
        raise HTTPException(400, "The camera frame must be a JPEG.")
    try:
        payload = base64.b64decode(data_url[len(JPEG_PREFIX):], validate=True)
        with Image.open(io.BytesIO(payload), formats=["JPEG"]) as source:
            if source.width * source.height > MAX_IMAGE_PIXELS:
                raise HTTPException(400, "The camera frame is too large.")
            image = ImageOps.exif_transpose(source).convert("RGB")
        image.thumbnail((1024, 1024))
        grayscale = image.convert("L")
        grayscale.thumbnail((128, 128))
        gray_arr = np.asarray(grayscale, dtype=np.float32)
        dark = (gray_arr < 51.0).mean() >= 0.95 or float(gray_arr.mean()) < 22.0
        if dark:
            return image, True
        if gray_arr.shape[0] >= 8 and gray_arr.shape[1] >= 8:
            lap = (
                -4.0 * gray_arr[1:-1, 1:-1]
                + gray_arr[:-2, 1:-1]
                + gray_arr[2:, 1:-1]
                + gray_arr[1:-1, :-2]
                + gray_arr[1:-1, 2:]
            )
            flat_or_covered = float(lap.var()) < 2.5 and float(gray_arr.std()) < 6.0
            overexposed = (gray_arr > 248.0).mean() >= 0.98 and float(lap.var()) < 4.0
            if flat_or_covered or overexposed:
                return image, True
        return image, False
    except (binascii.Error, UnidentifiedImageError, Image.DecompressionBombError, OSError):
        raise HTTPException(400, "The camera frame could not be read.") from None


VLM_INSTRUCTIONS = (
    "You are a vision assistant helping a blind or low-vision user locate an everyday object in a camera image. "
    "Respond ONLY with a single JSON object matching: "
    '{"status": "found" | "not_found" | "unclear", "x": float|null, "y": float|null, "box": [float,float,float,float]|null, "context": string|null}. '
    "Coordinates x, y and box [x1,y1,x2,y2] are normalized from 0.0 to 1.0 where (0.0, 0.0) is top-left and (1.0, 1.0) is bottom-right, "
    "marking the center and bounds of the requested object. Respect any requested color or detail. "
    'Use "unclear" only if the image is too blurry, dark, or obstructed to inspect. '
    'Use "not_found" if the object is not clearly visible; never guess. '
    'When "found", keep context short and helpful for placement (for example "on the wooden desk" or "next to the keyboard"), or null.'
)

SWEEP_VLM_INSTRUCTIONS = (
    "You are a vision assistant cataloguing everyday belongings in a room camera frame for a blind or low-vision user. "
    "Respond ONLY with a single JSON object matching: "
    '{"items": [{"label": string, "x": float, "y": float, "box": [float,float,float,float]|null, "context": string|null}]}. '
    "Include clearly visible everyday items (keys, wallet, glasses, phone, mug, bottle, remote, earbuds, charger, bag, laptop, book, medication, cane). "
    "Coordinates are normalized 0.0 to 1.0 from top-left. Keep context short (for example \"on the desk\"), or null."
)


def _encode_jpeg_b64(image: Image.Image, max_side: int = 768) -> str:
    scaled = image.copy()
    scaled.thumbnail((max_side, max_side))
    output = io.BytesIO()
    scaled.save(output, format="JPEG", quality=82)
    return base64.b64encode(output.getvalue()).decode("ascii")


def _extract_json_text(raw_text: str) -> str:
    text = raw_text.strip()
    if text.startswith("```"):
        text = re.sub(r"^```(?:json)?\s*|\s*```$", "", text, flags=re.IGNORECASE | re.DOTALL).strip()
    start = text.find("{")
    end = text.rfind("}")
    if start != -1 and end > start:
        return text[start:end + 1]
    return text


def _clean_box(raw_box) -> list[float] | None:
    if not isinstance(raw_box, (list, tuple)) or len(raw_box) != 4:
        return None
    try:
        x1, y1, x2, y2 = [max(0.0, min(1.0, float(v))) for v in raw_box]
    except (TypeError, ValueError):
        return None
    if x2 <= x1 or y2 <= y1:
        return None
    return [round(x1, 4), round(y1, 4), round(x2, 4), round(y2, 4)]


def _parse_vlm_observation(raw_text: str) -> Observation:
    data = json.loads(_extract_json_text(raw_text))
    status = str(data.get("status", "not_found")).strip().lower()
    if status not in {"found", "not_found", "unclear"}:
        status = "not_found"
    if status != "found":
        return Observation(status=status, x=None, y=None, context=None)
    x = max(0.0, min(1.0, float(data["x"])))
    y = max(0.0, min(1.0, float(data["y"])))
    box = _clean_box(data.get("box"))
    context_raw = data.get("context")
    context = str(context_raw).strip()[:120] if isinstance(context_raw, str) and context_raw.strip() else None
    return Observation(status="found", x=x, y=y, context=context, box=box)


def _parse_vlm_sweep(raw_text: str, room: str | None) -> SweepResult:
    data = json.loads(_extract_json_text(raw_text))
    raw_items = data.get("items") or []
    items: list[SweepItem] = []
    for entry in raw_items[:15]:
        if not isinstance(entry, dict):
            continue
        label = str(entry.get("label", "")).strip()[:60]
        if not label:
            continue
        try:
            x = max(0.0, min(1.0, float(entry["x"])))
            y = max(0.0, min(1.0, float(entry["y"])))
        except (KeyError, TypeError, ValueError):
            continue
        box = _clean_box(entry.get("box")) or [
            round(max(0.0, x - 0.08), 4),
            round(max(0.0, y - 0.08), 4),
            round(min(1.0, x + 0.08), 4),
            round(min(1.0, y + 0.08), 4),
        ]
        ctx_raw = entry.get("context")
        ctx = str(ctx_raw).strip()[:120] if isinstance(ctx_raw, str) and ctx_raw.strip() else None
        items.append(SweepItem(label=label, x=x, y=y, box=box, confidence=0.8, context=ctx))
    return SweepResult(status="ok", room=room, items=items)


def _get_openai_client():
    global _openai_client, _openai_client_key
    api_key = os.environ.get("OPENAI_API_KEY", "").strip()
    if not api_key:
        raise HTTPException(503, "OPENAI_API_KEY is not configured on the FindIt server.")
    base_url = os.environ.get("OPENAI_BASE_URL", "").strip()
    key_tuple = (api_key, base_url)
    with MODEL_LOCK:
        if _openai_client is None or _openai_client_key != key_tuple:
            from openai import OpenAI
            kwargs = {"api_key": api_key, "timeout": 18.0}
            if base_url:
                kwargs["base_url"] = base_url
            _openai_client = OpenAI(**kwargs)
            _openai_client_key = key_tuple
        return _openai_client


def find_object_openai(image: Image.Image, target: str) -> Observation:
    client = _get_openai_client()
    model_name = os.environ.get("OPENAI_MODEL", "gpt-4.1-mini").strip() or "gpt-4.1-mini"
    b64 = _encode_jpeg_b64(image)
    response = client.chat.completions.create(
        model=model_name,
        temperature=0,
        max_tokens=160,
        response_format={"type": "json_object"},
        messages=[
            {"role": "system", "content": VLM_INSTRUCTIONS},
            {
                "role": "user",
                "content": [
                    {"type": "text", "text": f"Locate this object: {target}"},
                    {"type": "image_url", "image_url": {"url": JPEG_PREFIX + b64, "detail": "low"}},
                ],
            },
        ],
    )
    content = response.choices[0].message.content or "{}"
    return _parse_vlm_observation(content)


def find_object_ollama(image: Image.Image, target: str) -> Observation:
    model_name = os.environ.get("FINDIT_OLLAMA_MODEL", "").strip()
    if not model_name:
        raise HTTPException(503, "FINDIT_OLLAMA_MODEL is not configured on the FindIt server.")
    base_url = (os.environ.get("FINDIT_OLLAMA_URL", "http://127.0.0.1:11434").strip() or "http://127.0.0.1:11434").rstrip("/")
    b64 = _encode_jpeg_b64(image)
    payload = {
        "model": model_name,
        "stream": False,
        "format": "json",
        "options": {"temperature": 0},
        "messages": [
            {
                "role": "user",
                "content": f"{VLM_INSTRUCTIONS}\n\nLocate this object: {target}",
                "images": [b64],
            }
        ],
    }
    with httpx.Client(timeout=20.0) as client:
        reply = client.post(f"{base_url}/api/chat", json=payload)
        reply.raise_for_status()
        content = reply.json().get("message", {}).get("content", "{}")
    return _parse_vlm_observation(content)


def sweep_openai(image: Image.Image, room: str | None) -> SweepResult:
    client = _get_openai_client()
    model_name = os.environ.get("OPENAI_MODEL", "gpt-4.1-mini").strip() or "gpt-4.1-mini"
    b64 = _encode_jpeg_b64(image)
    response = client.chat.completions.create(
        model=model_name,
        temperature=0,
        max_tokens=400,
        response_format={"type": "json_object"},
        messages=[
            {"role": "system", "content": SWEEP_VLM_INSTRUCTIONS},
            {
                "role": "user",
                "content": [
                    {"type": "text", "text": "List everyday belongings visible in this frame."},
                    {"type": "image_url", "image_url": {"url": JPEG_PREFIX + b64, "detail": "low"}},
                ],
            },
        ],
    )
    return _parse_vlm_sweep(response.choices[0].message.content or "{}", room)


def sweep_ollama(image: Image.Image, room: str | None) -> SweepResult:
    model_name = os.environ.get("FINDIT_OLLAMA_MODEL", "").strip()
    if not model_name:
        raise HTTPException(503, "FINDIT_OLLAMA_MODEL is not configured on the FindIt server.")
    base_url = (os.environ.get("FINDIT_OLLAMA_URL", "http://127.0.0.1:11434").strip() or "http://127.0.0.1:11434").rstrip("/")
    b64 = _encode_jpeg_b64(image)
    payload = {
        "model": model_name,
        "stream": False,
        "format": "json",
        "options": {"temperature": 0},
        "messages": [
            {
                "role": "user",
                "content": f"{SWEEP_VLM_INSTRUCTIONS}\n\nList everyday belongings visible in this frame.",
                "images": [b64],
            }
        ],
    }
    with httpx.Client(timeout=20.0) as client:
        reply = client.post(f"{base_url}/api/chat", json=payload)
        reply.raise_for_status()
        content = reply.json().get("message", {}).get("content", "{}")
    return _parse_vlm_sweep(content, room)


def inspect_frame(target: str, frame: str, enrolled_id: str | None = None) -> Observation:
    if not WORKERS.acquire(blocking=False):
        raise HTTPException(429, "The vision server is busy. FindIt will try again.")
    try:
        enrolled = _match_enrolled(target, enrolled_id)
        if target_prompt(target) is None and enrolled is None:
            raise HTTPException(400, "Include an object name, such as 'wallet' or 'red mug'.")
        image, unclear = prepare_jpeg(frame)
        if unclear:
            return Observation(status="unclear", x=None, y=None, context=None)
        provider = active_provider()
        try:
            if provider == "openai":
                return find_object_openai(image, target)
            if provider == "ollama":
                return find_object_ollama(image, target)
            if find_object is not _ORIG_FIND_OBJECT:
                location = find_object(image, target)
                if location is None:
                    return Observation(status="not_found", x=None, y=None, context=None)
                if len(location) == 2:
                    x, y = location
                    context = None
                else:
                    x, y, context = location
                return Observation(status="found", x=x, y=y, context=context)
            return _detect_local_observation(image, target, enrolled_item=enrolled)
        except HTTPException:
            raise
        except Exception:
            log.exception("Vision detection failed for provider=%s.", provider)
            raise HTTPException(503, f"The {provider} object detector could not run. Check the vision server setup.") from None
    finally:
        WORKERS.release()


def sweep_frame(frame: str, room: str | None = None) -> SweepResult:
    clean_room = " ".join(room.split())[:60] if room and room.strip() else None
    if not WORKERS.acquire(blocking=False):
        raise HTTPException(429, "The vision server is busy. FindIt will try again.")
    try:
        image, unclear = prepare_jpeg(frame)
        if unclear:
            return SweepResult(status="unclear", room=clean_room, items=[])
        provider = active_provider()
        try:
            if provider == "openai":
                return sweep_openai(image, clean_room)
            if provider == "ollama":
                return sweep_ollama(image, clean_room)
            return sweep_local(image, clean_room)
        except HTTPException:
            raise
        except Exception:
            log.exception("Room sweep failed for provider=%s.", provider)
            raise HTTPException(503, f"The {provider} object detector could not run. Check the vision server setup.") from None
    finally:
        WORKERS.release()


def enroll_frame(name: str, frame: str, box: list[float] | None = None) -> dict:
    if not WORKERS.acquire(blocking=False):
        raise HTTPException(429, "The vision server is busy. Try capturing the reference again.")
    try:
        return enroll_item(name, frame, box)
    finally:
        WORKERS.release()


@asynccontextmanager
async def lifespan(app: FastAPI):
    app.state.access_code = os.environ.get("FINDIT_ACCESS_CODE", "").strip()
    if active_provider() == "local":
        await run_in_threadpool(warmup_model)
    discovery = None
    udp_discovery = None
    advertise = os.environ.get("FINDIT_ADVERTISE", "").strip().lower() in {"1", "true", "yes"}
    if advertise:
        port = int(os.environ.get("FINDIT_PORT", "8765"))
        try:
            udp_discovery = start_udp_discovery(port)
        except Exception:
            log.exception("UDP Wi-Fi discovery could not start.")
        try:
            discovery = await run_in_threadpool(register_lan_service, port)
        except Exception:
            log.exception("mDNS Wi-Fi discovery could not start; manual server entry is still available.")
    try:
        yield
    finally:
        if udp_discovery is not None:
            stop_event, thread = udp_discovery
            stop_event.set()
            await run_in_threadpool(thread.join, 1.0)
        if discovery is not None:
            zeroconf, service = discovery
            try:
                await run_in_threadpool(zeroconf.unregister_service, service)
            except Exception:
                log.exception("Could not withdraw the FindIt Wi-Fi announcement.")
            await run_in_threadpool(zeroconf.close)

app = FastAPI(title="FindIt local vision", version="2.0", lifespan=lifespan)


def verify_access(request: Request) -> None:
    code = request.app.state.access_code
    if code:
        provided = request.headers.get("Authorization", "").encode("utf-8")
        if not hmac.compare_digest(provided, ("Bearer " + code).encode("utf-8")):
            raise HTTPException(401, "Check the FindIt access code in Connection settings.")
        return
    try:
        peer = ip_address(request.client.host) if request.client else None
    except ValueError:
        peer = None
    if peer is None or not peer.is_loopback:
        raise HTTPException(403, "The server needs a FindIt access code for remote connections.")


@app.get("/health")
async def health(request: Request):
    verify_access(request)
    return {"service": "findit", "ready": provider_ready(), "provider": active_provider()}


async def _read_json_body(request: Request, schema_cls, error_message: str):
    if not request.headers.get("content-type", "").lower().startswith("application/json"):
        raise HTTPException(415, "Send the request body as JSON.")
    body = bytearray()
    async for chunk in request.stream():
        if len(body) + len(chunk) > MAX_REQUEST_BYTES:
            raise HTTPException(413, "The camera frame is too large.")
        body.extend(chunk)
    try:
        return schema_cls.model_validate_json(body)
    except ValidationError:
        raise HTTPException(400, error_message) from None


@app.post("/detect", response_model=Observation)
async def detect(request: Request):
    verify_access(request)
    scan = await _read_json_body(request, ScanInput, "Send an object name and a JPEG camera frame.")
    target = " ".join(scan.target.split())
    if not target:
        raise HTTPException(400, "Enter the name of an object to find.")
    return await run_in_threadpool(inspect_frame, target, scan.frame, scan.enrolled_id)


@app.post("/sweep", response_model=SweepResult)
async def sweep(request: Request):
    verify_access(request)
    payload = await _read_json_body(request, SweepInput, "Send a JPEG camera frame to sweep.")
    return await run_in_threadpool(sweep_frame, payload.frame, payload.room)


@app.post("/enroll")
async def enroll(request: Request):
    verify_access(request)
    payload = await _read_json_body(request, EnrollInput, "Send an item name and a JPEG reference frame.")
    return await run_in_threadpool(enroll_frame, payload.name, payload.frame, payload.box)


@app.get("/enrolled")
async def get_enrolled(request: Request):
    verify_access(request)
    items = await run_in_threadpool(list_enrolled)
    return {
        "items": [
            {
                "id": item["id"],
                "name": item["name"],
                "box": item["box"],
                "has_visual_prompt": bool(isinstance(item.get("vpe"), np.ndarray) and item["vpe"].size > 0),
                "created_at": item["created_at"],
            }
            for item in items
        ]
    }


@app.delete("/enrolled/{item_id}")
async def remove_enrolled(item_id: str, request: Request):
    verify_access(request)
    deleted = await run_in_threadpool(delete_enrolled, item_id)
    if not deleted:
        raise HTTPException(404, "Enrolled item not found.")
    return {"status": "deleted", "id": item_id}
