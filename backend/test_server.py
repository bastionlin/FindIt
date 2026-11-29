"""Unit and HTTP contract checks for FindIt's local object detector."""

import base64
import io
import os
import unittest
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

import numpy as np
from fastapi.testclient import TestClient
from PIL import Image, ImageDraw

import server
from server import JPEG_PREFIX, app


def frame(bg="white", rect_color="red"):
    image = Image.new("RGB", (96, 64), bg)
    if rect_color is not None:
        ImageDraw.Draw(image).rectangle((34, 18, 61, 46), fill=rect_color)
    output = io.BytesIO()
    image.save(output, format="JPEG")
    return JPEG_PREFIX + base64.b64encode(output.getvalue()).decode("ascii")


def _fake_tensor(value):
    return [SimpleNamespace(detach=lambda: SimpleNamespace(cpu=lambda: SimpleNamespace(
        tolist=lambda: value,
        item=lambda: value,
    )))]


class LocalDetectorContractTest(unittest.TestCase):
    def test_health_and_object_detection(self):
        with patch.dict(os.environ, {"FINDIT_ACCESS_CODE": "local-test"}):
            with patch("server.warmup_model"), patch("server.find_object", side_effect=[(.5, .5, "on the desk"), None]):
                with TestClient(app) as client:
                    auth = {"Authorization": "Bearer local-test"}
                    self.assertEqual(client.get("/health").status_code, 401)
                    self.assertEqual(client.get("/health", headers=auth).json(),
                                     {"service": "findit", "ready": True, "provider": "local"})
                    response = client.post("/detect", headers=auth,
                                           json={"target": "red mug", "frame": frame()})
                    self.assertEqual(response.status_code, 200)
                    result = response.json()
                    self.assertEqual(result["status"], "found")
                    self.assertAlmostEqual(result["x"], .5, delta=.01)
                    self.assertAlmostEqual(result["y"], .5, delta=.01)
                    self.assertEqual(result["context"], "on the desk")
                    absent = client.post("/detect", headers=auth,
                                         json={"target": "wallet", "frame": frame()})
                    self.assertEqual(absent.json()["status"], "not_found")

    def test_object_name_and_valid_jpeg_are_required(self):
        with patch.dict(os.environ, {"FINDIT_ACCESS_CODE": "local-test"}):
            with patch("server.warmup_model"):
                with TestClient(app) as client:
                    auth = {"Authorization": "Bearer local-test"}
                    no_object = client.post("/detect", headers=auth,
                        json={"target": "black", "frame": frame()})
                    self.assertEqual(no_object.status_code, 400)
                    invalid = client.post("/detect", headers=auth,
                        json={"target": "red wallet", "frame": JPEG_PREFIX + "invalid"})
                    self.assertEqual(invalid.status_code, 400)

    def test_parse_target_and_prompts(self):
        prompt, color = server.parse_target("dark blue wallet")
        self.assertEqual(prompt, "wallet")
        self.assertEqual(color, ("blue", "dark"))

        light_prompt, light_color = server.parse_target("night light")
        self.assertEqual(light_prompt, "night light")
        self.assertIsNone(light_color)

        prompts = server.detection_prompts("my earbuds")
        self.assertEqual(prompts[0], "earbuds")
        self.assertIn("airpods", prompts)

    def test_color_coverage_prefers_interior_match(self):
        image = Image.new("RGB", (100, 100), "white")
        ImageDraw.Draw(image).rectangle((25, 25, 75, 75), fill=(20, 20, 20))
        cov_black = server.color_coverage(image, [10.0, 10.0, 90.0, 90.0], ("neutral", "black"))
        cov_red = server.color_coverage(image, [10.0, 10.0, 90.0, 90.0], ("red", ""))
        self.assertGreater(cov_black, 0.5)
        self.assertLess(cov_red, 0.02)

    def test_prepare_jpeg_rejects_dark_and_uniform_frames(self):
        _, dark_unclear = server.prepare_jpeg(frame(bg=(8, 8, 8), rect_color=None))
        self.assertTrue(dark_unclear)

        _, flat_unclear = server.prepare_jpeg(frame(bg=(140, 140, 140), rect_color=None))
        self.assertTrue(flat_unclear)

        img, normal_unclear = server.prepare_jpeg(frame(bg="white", rect_color="red"))
        self.assertFalse(normal_unclear)
        self.assertEqual(img.size, (96, 64))

    def test_enhance_low_light_boosts_dim_frame(self):
        dim = Image.new("RGB", (128, 128), (35, 35, 35))
        ImageDraw.Draw(dim).rectangle((32, 32, 96, 96), fill=(65, 65, 65))
        out = server._enhance_low_light(dim)
        self.assertGreater(np.asarray(out).mean(), np.asarray(dim).mean() + 15.0)
        self.assertGreater(np.asarray(out).std(), np.asarray(dim).std())

    def test_find_object_filters_color_and_adds_surface_context(self):
        image = Image.new("RGB", (200, 200), "white")
        ImageDraw.Draw(image).rectangle((20, 20, 180, 180), fill=(180, 150, 120))
        ImageDraw.Draw(image).rectangle((80, 80, 120, 120), fill=(210, 25, 25))

        # Prompts for "red mug" will put target prompts first, then anchors including "desk"
        prompts = server.detection_prompts("red mug")
        desk_index = len(prompts)  # "desk" is the first anchor in SURFACE_ANCHORS

        boxes = [
            SimpleNamespace(
                cls=_fake_tensor(0),
                xyxy=_fake_tensor([80.0, 80.0, 120.0, 120.0]),
                conf=_fake_tensor(0.65),
            ),
            SimpleNamespace(
                cls=_fake_tensor(desk_index),
                xyxy=_fake_tensor([20.0, 20.0, 180.0, 180.0]),
                conf=_fake_tensor(0.75),
            ),
        ]
        mock_model = MagicMock()
        mock_model.predict.return_value = [SimpleNamespace(boxes=boxes)]

        with patch("server.get_model", return_value=mock_model), patch.object(server, "_active_prompts", None):
            found = server.find_object(image, "red mug")
        self.assertIsNotNone(found)
        x, y, context = found
        self.assertAlmostEqual(x, 0.5, delta=0.01)
        self.assertAlmostEqual(y, 0.5, delta=0.01)
        self.assertEqual(context, "on the desk")

    def test_color_coverage_uses_segmentation_polygon(self):
        image = Image.new("RGB", (100, 100), "white")
        ImageDraw.Draw(image).polygon([(50, 15), (85, 50), (50, 85), (15, 50)], fill=(210, 20, 20))
        polygon = np.array([[50, 15], [85, 50], [50, 85], [15, 50]], dtype=np.float32)
        cov = server.color_coverage(image, [15.0, 15.0, 85.0, 85.0], ("red", ""), polygon=polygon)
        self.assertGreater(cov, 0.90)

    def test_provider_selection_and_vlm_parsing(self):
        with patch.dict(os.environ, {"FINDIT_PROVIDER": "auto", "OPENAI_API_KEY": "", "FINDIT_OLLAMA_MODEL": ""}, clear=False):
            self.assertEqual(server.active_provider(), "local")
            self.assertTrue(server.provider_ready())
        with patch.dict(os.environ, {"FINDIT_PROVIDER": "auto", "OPENAI_API_KEY": "sk-test"}, clear=False):
            self.assertEqual(server.active_provider(), "openai")
            self.assertTrue(server.provider_ready())
        with patch.dict(os.environ, {"FINDIT_PROVIDER": "openai", "OPENAI_API_KEY": ""}, clear=False):
            self.assertEqual(server.active_provider(), "openai")
            self.assertFalse(server.provider_ready())
        with patch.dict(os.environ, {"FINDIT_PROVIDER": "auto", "OPENAI_API_KEY": "", "FINDIT_OLLAMA_MODEL": "moondream"}, clear=False):
            self.assertEqual(server.active_provider(), "ollama")
            self.assertTrue(server.provider_ready())

        obs = server._parse_vlm_observation('```json\n{"status": "found", "x": 1.2, "y": 0.4, "context": "on the table"}\n```')
        self.assertEqual(obs.status, "found")
        self.assertEqual(obs.x, 1.0)
        self.assertEqual(obs.y, 0.4)
        self.assertEqual(obs.context, "on the table")

        missing = server._parse_vlm_observation('{"status": "not_found", "x": 0.5, "y": 0.5, "context": "ignored"}')
        self.assertEqual(missing.status, "not_found")
        self.assertIsNone(missing.x)
        self.assertIsNone(missing.context)

    def test_inspect_frame_routes_to_openai_and_ollama(self):
        sample_frame = frame(bg="white", rect_color="red")
        with patch.dict(os.environ, {"FINDIT_PROVIDER": "openai", "OPENAI_API_KEY": "sk-test"}):
            mock_obs = server.Observation(status="found", x=0.25, y=0.75, context="by the laptop")
            with patch("server.find_object_openai", return_value=mock_obs) as mock_openai:
                result = server.inspect_frame("red mug", sample_frame)
                mock_openai.assert_called_once()
                self.assertEqual(result, mock_obs)

        with patch.dict(os.environ, {"FINDIT_PROVIDER": "ollama", "FINDIT_OLLAMA_MODEL": "qwen2.5vl:3b"}):
            mock_obs = server.Observation(status="not_found", x=None, y=None, context=None)
            with patch("server.find_object_ollama", return_value=mock_obs) as mock_ollama:
                result = server.inspect_frame("wallet", sample_frame)
                mock_ollama.assert_called_once()
                self.assertEqual(result, mock_obs)

    def test_detect_returns_bounding_box_confidence_and_label(self):
        image = Image.new("RGB", (200, 100), "white")
        ImageDraw.Draw(image).rectangle((40, 20, 100, 80), fill=(210, 25, 25))
        prompts = server.detection_prompts("red mug")
        boxes = [
            SimpleNamespace(
                cls=_fake_tensor(0),
                xyxy=_fake_tensor([40.0, 20.0, 100.0, 80.0]),
                conf=_fake_tensor(0.82),
            )
        ]
        mock_model = MagicMock()
        mock_model.predict.return_value = [SimpleNamespace(boxes=boxes)]
        with patch("server.get_model", return_value=mock_model), patch.object(server, "_active_prompts", None):
            obs = server._detect_local_observation(image, "red mug")
        self.assertEqual(obs.status, "found")
        self.assertEqual(obs.box, [0.2, 0.2, 0.5, 0.8])
        self.assertAlmostEqual(obs.confidence, 0.82, delta=0.01)
        self.assertEqual(obs.label, "mug")

    def test_enroll_list_delete_and_sweep_endpoints(self):
        import tempfile

        with tempfile.TemporaryDirectory() as tmpdir:
            prompts = [*server.SWEEP_OBJECTS, *[a for a in (*server.SURFACE_ANCHORS.keys(), *server.LANDMARK_ANCHORS) if a not in server.SWEEP_OBJECTS]]
            desk_idx = prompts.index("desk")
            mug_idx = prompts.index("mug")
            wallet_idx = prompts.index("wallet")

            sweep_boxes = [
                SimpleNamespace(cls=_fake_tensor(mug_idx), xyxy=_fake_tensor([10.0, 10.0, 40.0, 40.0]), conf=_fake_tensor(0.75)),
                SimpleNamespace(cls=_fake_tensor(wallet_idx), xyxy=_fake_tensor([50.0, 20.0, 80.0, 45.0]), conf=_fake_tensor(0.68)),
                SimpleNamespace(cls=_fake_tensor(desk_idx), xyxy=_fake_tensor([5.0, 5.0, 90.0, 60.0]), conf=_fake_tensor(0.85)),
            ]
            mock_model = MagicMock()
            mock_model.predict.return_value = [SimpleNamespace(boxes=sweep_boxes)]

            with patch.dict(os.environ, {"FINDIT_ACCESS_CODE": "local-test", "FINDIT_ENROLLED_DIR": tmpdir}):
                with patch("server.warmup_model"), patch("server.get_model", return_value=mock_model), patch.object(server, "_active_prompts", None):
                    with TestClient(app) as client:
                        auth = {"Authorization": "Bearer local-test"}

                        enroll_res = client.post(
                            "/enroll",
                            headers=auth,
                            json={"name": "my red mug", "frame": frame(), "box": [0.2, 0.2, 0.7, 0.8]},
                        )
                        self.assertEqual(enroll_res.status_code, 200)
                        enrolled = enroll_res.json()
                        self.assertEqual(enrolled["status"], "enrolled")
                        self.assertEqual(enrolled["id"], "red-mug")

                        listed = client.get("/enrolled", headers=auth).json()["items"]
                        self.assertEqual(len(listed), 1)
                        self.assertEqual(listed[0]["name"], "my red mug")

                        sweep_res = client.post(
                            "/sweep",
                            headers=auth,
                            json={"frame": frame(), "room": "Office"},
                        )
                        self.assertEqual(sweep_res.status_code, 200)
                        sweep_data = sweep_res.json()
                        self.assertEqual(sweep_data["status"], "ok")
                        self.assertEqual(sweep_data["room"], "Office")
                        labels = [item["label"] for item in sweep_data["items"]]
                        self.assertIn("mug", labels)
                        self.assertIn("wallet", labels)
                        mug_item = next(it for it in sweep_data["items"] if it["label"] == "mug")
                        self.assertEqual(mug_item["context"], "on the desk")

                        del_res = client.delete("/enrolled/red-mug", headers=auth)
                        self.assertEqual(del_res.status_code, 200)
                        self.assertEqual(client.get("/enrolled", headers=auth).json()["items"], [])


if __name__ == "__main__":
    unittest.main()
