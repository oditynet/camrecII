import os
import json
import glob
import shutil
import random

SRC_DIR = "dataset_images"
OUT_DIR = "dataset_ready"

for split in ["train", "val"]:
    os.makedirs(f"{OUT_DIR}/{split}/images", exist_ok=True)
    os.makedirs(f"{OUT_DIR}/{split}/labels", exist_ok=True)

json_files = sorted(glob.glob(f"{SRC_DIR}/*.json"))
random.seed(42)
random.shuffle(json_files)

split_idx = int(len(json_files) * 0.8)
splits = {"train": json_files[:split_idx], "val": json_files[split_idx:]}

for split_name, files in splits.items():
    for j_path in files:
        with open(j_path, "r", encoding="utf-8") as f:
            data = json.load(f)

        img_w = data["imageWidth"]
        img_h = data["imageHeight"]
        img_name = data["imagePath"]
        src_img = os.path.join(SRC_DIR, img_name)

        if not os.path.exists(src_img):
            continue

        shutil.copy(src_img, f"{OUT_DIR}/{split_name}/images/{img_name}")

        txt_name = os.path.splitext(img_name)[0] + ".txt"
        lines = []
        for shape in data.get("shapes", []):
            if shape.get("shape_type") != "rectangle":
                continue
            pts = shape["points"]
            x1, y1 = pts[0]
            x2, y2 = pts[1]

            xmin, xmax = min(x1, x2), max(x1, x2)
            ymin, ymax = min(y1, y2), max(y1, y2)

            # Нормализуем координаты в диапазон [0.0 .. 1.0]
            cx = ((xmin + xmax) / 2.0) / img_w
            cy = ((ymin + ymax) / 2.0) / img_h
            bw = (xmax - xmin) / img_w
            bh = (ymax - ymin) / img_h

            # Класс 0 (метка "1" -> индекс 0)
            lines.append(f"0 {cx:.6f} {cy:.6f} {bw:.6f} {bh:.6f}")

        with open(f"{OUT_DIR}/{split_name}/labels/{txt_name}", "w", encoding="utf-8") as out_f:
            out_f.write("\n".join(lines))

print(f"Готово! Train: {len(splits['train'])} кадров, Val: {len(splits['val'])} кадров.")

