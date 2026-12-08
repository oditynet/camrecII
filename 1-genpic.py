import cv2
import os
import glob

os.makedirs("dataset_images", exist_ok=True)
video_files = glob.glob("camrecii/*.mp4")

for v_idx, video_path in enumerate(video_files):
    cap = cv2.VideoCapture(video_path)
    fps = cap.get(cv2.CAP_PROP_FPS) or 30
    step = max(1, int(fps // 5))  # Сохраняем 5 кадров в секунду
    frame_id = 0
    saved = 0
    while True:
        ret, frame = cap.read()
        if not ret:
            break
        if frame_id % step == 0:
            out_name = f"dataset_images/vid{v_idx:03d}_frame{saved:04d}.jpg"
            cv2.imwrite(out_name, frame)
            saved += 1
        frame_id += 1
    cap.release()
print("Готово! Все кадры сохранены в папку dataset_images.")
