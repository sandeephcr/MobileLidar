"""
Export a zero-shot YOLO-World pole detector to ONNX for the PoleCheck app.

YOLO-World is an open-vocabulary detector: you give it text prompts and it finds matching
objects without training. The prompts are baked into the exported model, so changing them
means re-exporting.

Setup (once), from D:\\MobileLidar\\ml:
    tools\\uv.exe venv --python 3.12 .venv
    tools\\uv.exe pip install --python .venv\\Scripts\\python.exe torch torchvision --index-url https://download.pytorch.org/whl/cpu
    tools\\uv.exe pip install --python .venv\\Scripts\\python.exe ultralytics onnx onnxslim

Run:
    .venv\\Scripts\\python.exe export_pole_model.py            # writes into the app's assets
    .venv\\Scripts\\python.exe export_pole_model.py --test some_pole_photo.jpg
"""
import argparse
import json
import shutil
from pathlib import Path

from ultralytics import YOLOWorld

# Several phrasings help zero-shot recall; all map to "a pole" in the app.
PROMPTS = ["utility pole", "electric pole", "concrete pole", "telephone pole"]

ASSETS = Path(__file__).resolve().parent.parent / "app" / "android" / "app" / "src" / "main" / "assets" / "models"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", default="yolov8s-worldv2.pt", help="s = good speed/accuracy balance on phones")
    ap.add_argument("--imgsz", type=int, default=480, help="smaller = faster on the phone, worse for distant poles")
    ap.add_argument("--test", help="optional image to sanity-check detections before exporting")
    args = ap.parse_args()

    model = YOLOWorld(args.weights)
    model.set_classes(PROMPTS)

    if args.test:
        for r in model.predict(args.test, imgsz=args.imgsz, conf=0.1):
            r.save(filename="test_detections.jpg")
            print(f"{len(r.boxes)} boxes -> test_detections.jpg")

    onnx_path = Path(model.export(format="onnx", imgsz=args.imgsz, simplify=True, opset=17, nms=False))

    ASSETS.mkdir(parents=True, exist_ok=True)
    shutil.copy(onnx_path, ASSETS / "pole_detector.onnx")
    (ASSETS / "pole_detector.json").write_text(
        json.dumps({"imgsz": args.imgsz, "classes": PROMPTS, "source": args.weights}, indent=2)
    )
    size_mb = (ASSETS / "pole_detector.onnx").stat().st_size / 1e6
    print(f"Wrote {ASSETS / 'pole_detector.onnx'} ({size_mb:.1f} MB) — rebuild the app to bundle it.")


if __name__ == "__main__":
    main()
