import os
import glob
import cv2
import torch
import torch.nn as nn
from torch.utils.data import Dataset, DataLoader

IMG_SIZE = 320
GRID_SIZE = 10  # Сетка 10x10 ячеек на кадре

class PedestrianDataset(Dataset):
    def __init__(self, split):
        self.img_paths = sorted(glob.glob(f"dataset_ready/{split}/images/*.jpg"))
        self.split = split

    def __len__(self):
        return len(self.img_paths)

    def __getitem__(self, idx):
        img_path = self.img_paths[idx]
        img = cv2.imread(img_path)
        img = cv2.cvtColor(img, cv2.COLOR_BGR2RGB)
        img = cv2.resize(img, (IMG_SIZE, IMG_SIZE))
        img_tensor = torch.from_numpy(img).permute(2, 0, 1).float() / 255.0

        # Целевая матрица [GRID_SIZE, GRID_SIZE, 5]: (conf, x_cell, y_cell, w, h)
        target = torch.zeros((GRID_SIZE, GRID_SIZE, 5), dtype=torch.float32)

        lbl_name = os.path.splitext(os.path.basename(img_path))[0] + ".txt"
        lbl_path = f"dataset_ready/{self.split}/labels/{lbl_name}"
        if os.path.exists(lbl_path):
            with open(lbl_path, "r") as f:
                for line in f:
                    parts = line.strip().split()
                    if len(parts) != 5:
                        continue
                    _, cx, cy, bw, bh = map(float, parts)
                    gx = min(GRID_SIZE - 1, int(cx * GRID_SIZE))
                    gy = min(GRID_SIZE - 1, int(cy * GRID_SIZE))
                    x_cell = cx * GRID_SIZE - gx
                    y_cell = cy * GRID_SIZE - gy
                    target[gy, gx] = torch.tensor([1.0, x_cell, y_cell, bw, bh])

        return img_tensor, target

# Собственная нейросеть с нуля
class CustomPedestrianNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.features = nn.Sequential(
            nn.Conv2d(3, 16, 3, stride=2, padding=1), nn.BatchNorm2d(16), nn.SiLU(),   # 160x160
            nn.Conv2d(16, 32, 3, stride=2, padding=1), nn.BatchNorm2d(32), nn.SiLU(),  # 80x80
            nn.Conv2d(32, 64, 3, stride=2, padding=1), nn.BatchNorm2d(64), nn.SiLU(),  # 40x40
            nn.Conv2d(64, 128, 3, stride=2, padding=1), nn.BatchNorm2d(128), nn.SiLU(),# 20x20
            nn.Conv2d(128, 256, 3, stride=2, padding=1), nn.BatchNorm2d(256), nn.SiLU(),# 10x10
            nn.Conv2d(256, 5, 1)  # Выход: [B, 5, 10, 10]
        )

    def forward(self, x):
        out = self.features(x)
        out = out.permute(0, 2, 3, 1)  # [B, 10, 10, 5]
        return torch.sigmoid(out)

def yolo_like_loss(pred, target):
    obj_mask = target[..., 0] == 1.0
    noobj_mask = target[..., 0] == 0.0

    # Ошибка уверенности (есть пешеход / нет пешехода)
    loss_conf_obj = nn.functional.mse_loss(pred[obj_mask][..., 0], target[obj_mask][..., 0]) if obj_mask.any() else 0.0
    loss_conf_noobj = nn.functional.mse_loss(pred[noobj_mask][..., 0], target[noobj_mask][..., 0]) if noobj_mask.any() else 0.0

    # Ошибка координат рамки только там, где есть пешеход
    loss_box = nn.functional.mse_loss(pred[obj_mask][..., 1:], target[obj_mask][..., 1:]) if obj_mask.any() else 0.0
    return 5.0 * loss_box + loss_conf_obj + 0.5 * loss_conf_noobj

device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
print("Обучение на устройстве:", device)

train_loader = DataLoader(PedestrianDataset("train"), batch_size=8, shuffle=True)
val_loader = DataLoader(PedestrianDataset("val"), batch_size=8, shuffle=False)

model = CustomPedestrianNet().to(device)
optimizer = torch.optim.Adam(model.parameters(), lr=1e-3)

for epoch in range(1, 51):
    model.train()
    total_loss = 0.0
    for imgs, targets in train_loader:
        imgs, targets = imgs.to(device), targets.to(device)
        optimizer.zero_grad()
        preds = model(imgs)
        loss = yolo_like_loss(preds, targets)
        loss.backward()
        optimizer.step()
        total_loss += loss.item()

    if epoch % 5 == 0 or epoch == 1:
        print(f"Эпоха {epoch:02d}/50 | Ошибка (Loss): {total_loss / max(1, len(train_loader)):.4f}")

torch.save(model.state_dict(), "my_pedestrian_net.pt")

# Экспорт в ONNX для запуска на Android и ПК
dummy_input = torch.randn(1, 3, IMG_SIZE, IMG_SIZE, device=device)
torch.onnx.export(model, dummy_input, "my_pedestrian_net.onnx", input_names=["image"], output_names=["output"])
print("Модель сохранена: my_pedestrian_net.pt и my_pedestrian_net.onnx")

