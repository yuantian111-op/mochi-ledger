#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Mochi 记账（自动记账 App）二次元素材批量生成脚本 —— 基于本机 MOSS-Image (ComfyUI 8189)

依赖：仅 Python 标准库（HTTP 提交与下载），裁剪/缩放用 Pillow（可用 C:\\MiniMaxH3\\venv\\Scripts\\python.exe 运行）。
引擎前置：ComfyUI-moss 已在 http://127.0.0.1:8189 运行（日常档 8 步 / cfg 3.0 / euler / simple）。

用法：
  python gen_assets.py --list                      # 查看全部素材任务
  python gen_assets.py --only mascot_normal        # 只跑指定名称（可逗号分隔多个）
  python gen_assets.py --all                       # 跑全部任务
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
ASSETS_DIR = os.path.normpath(os.path.join(HERE, "..", "assets"))
HOST_DEFAULT = "http://127.0.0.1:8189"

UNET = "moss_image_sft_int8_convrot.safetensors"
CLIP = "qwen3.5_9b_w4a8_gptq.safetensors"
VAE = "flux2-vae_small.safetensors"

# 已核对 ComfyUI /object_info/LoraLoaderModelOnly 的真实 lora_name
LORAS_BASE = [
    ("moss_8steps_dmd2_lora.safetensors", 1.0),          # 日常档加速 LoRA（必须紧跟 UNETLoader，且只挂一个）
    ("moss_anime_lora.safetensors", 0.65),               # 动漫画风
    ("ba\\moss_ba_style.safetensors", 0.55),             # 日系手游赛璐璐画风
    ("community\\AestheticMasterpiece.safetensors", 0.40)  # 提审美、压塑料感
]

# 吉祥物「糯糯（Mochi）」统一人设锚点：所有差分必须保持这段不变，保证角色一致
CHAR_ANCHOR = (
    "chibi, 1girl, solo, cat ears, short fluffy white hair, amber eyes, "
    "a tiny golden abacus hairpin on her bangs, cream knitted cardigan, "
    "white collared shirt, mint green bow tie"
)
STYLE_ANCHOR = (
    "masterpiece, best quality, clean lineart, cel shading, soft pastel color palette, "
    "anime illustration, simple white background, solid white background"
)
NEG_DEFAULT = (
    "worst quality, low quality, bad anatomy, bad hands, extra fingers, missing fingers, "
    "deformed, blurry, watermark, text, signature, logo, realistic, photo, 3d render, "
    "complex background, gradient background, dark background, nsfw"
)

# 每个任务: name, subdir, body(角色锚点之后的动作/构图描述), size, seed, extra_neg(可选)
JOBS = [
    {
        "name": "mascot_normal", "subdir": "mascot", "size": (1024, 1024), "seed": 20261226,
        "body": "full body, standing, hugging a small mint-green ledger book against her chest, "
                "gentle happy smile, looking at viewer, head slightly tilted, centered composition"
    },
    {
        "name": "mascot_happy", "subdir": "mascot", "size": (1024, 1024), "seed": 20261226,
        "body": "full body, standing, hugging a small mint-green ledger book, "
                "bright cheerful smile, eyes closed in happy crescent eyes, small sparkles around her, "
                "looking at viewer, centered composition"
    },
    {
        "name": "mascot_worried", "subdir": "mascot", "size": (1024, 1024), "seed": 20261226,
        "body": "full body, standing, holding her ledger book nervously, "
                "worried expression, sweat drop on temple, wavy mouth, eyebrows raised in concern, "
                "hands clutching ledger near chest, centered composition"
    },
    {
        "name": "mascot_cry", "subdir": "mascot", "size": (1024, 1024), "seed": 20261226,
        "body": "full body, sitting on the floor, holding an empty open wallet, "
                "crying with big teary eyes and visible tears streaming down cheeks, open mouth wail, "
                "cat ears drooping down, centered composition"
    },
    {
        "name": "mascot_salary", "subdir": "mascot", "size": (1024, 1024), "seed": 20261226,
        "body": "full body, jumping happily with joy, holding up a gold coin above her head, "
                "excited open-mouth smile, sparkling eyes, confetti and gold coins floating around her, "
                "centered composition"
    },
    {
        "name": "empty_bills", "subdir": "banner", "size": (1216, 832), "seed": 20261227,
        "body": "full body, sitting at a tidy small wooden desk, resting her cheek on one hand, "
                "dozing off sleepily with closed eyes and a tiny bubble from nose, "
                "an open blank ledger book and a cute cat-shaped calculator on the desk, "
                "a potted small green succulent plant beside, warm soft daylight, wide horizontal composition"
    },
    {
        "name": "app_icon", "subdir": "icon", "size": (1024, 1024), "seed": 20261228,
        "body": "icon, close-up bust portrait of cute chibi cat-ear girl accountant, "
                "holding a mint-green book with a gold coin emblem, smiling brightly, "
                "subject centered and occupying about 60 percent of the canvas, generous white margin all around, "
                "flat pastel mint and cream badge background circle behind character, sticker icon style",
        "extra_neg": "small subject, text, letters, numbers, border frame"
    },
]


def post_json(base, path, payload, timeout=60):
    data = json.dumps(payload).encode("utf-8")
    req = urllib.request.Request(base + path, data=data, headers={"Content-Type": "application/json"})
    return json.loads(urllib.request.urlopen(req, timeout=timeout).read().decode("utf-8"))


def get_json(base, path, timeout=120):
    return json.loads(urllib.request.urlopen(base + path, timeout=timeout).read().decode("utf-8"))


def build_graph(job):
    prompt = f"{STYLE_ANCHOR}, {CHAR_ANCHOR}, {job['body']}"
    neg = NEG_DEFAULT + (", " + job["extra_neg"] if job.get("extra_neg") else "")
    w, h = job["size"]
    g = {
        "1": {"class_type": "UNETLoader", "inputs": {"unet_name": UNET, "weight_dtype": "default"}},
        "2": {"class_type": "CLIPLoader", "inputs": {"clip_name": CLIP, "type": "moss_image", "device": "default"}},
        "3": {"class_type": "VAELoader", "inputs": {"vae_name": VAE}},
        "5": {"class_type": "CLIPTextEncode", "inputs": {"clip": ["2", 0], "text": prompt}},
        "6": {"class_type": "CLIPTextEncode", "inputs": {"clip": ["2", 0], "text": neg}},
        "7": {"class_type": "EmptyFlux2LatentImage", "inputs": {"width": w, "height": h, "batch_size": 1}},
    }
    chain = ["1", 0]
    loras = job.get("loras", LORAS_BASE)
    for i, (lname, strength) in enumerate(loras):
        nid = str(20 + i)
        g[nid] = {"class_type": "LoraLoaderModelOnly",
                  "inputs": {"model": chain, "lora_name": lname, "strength_model": strength}}
        chain = [nid, 0]
    g["9"] = {"class_type": "KSampler", "inputs": {
        "model": chain, "seed": job["seed"], "steps": 8, "cfg": 3.0,
        "sampler_name": "euler", "scheduler": "simple",
        "positive": ["5", 0], "negative": ["6", 0], "latent_image": ["7", 0], "denoise": 1.0
    }}
    g["10"] = {"class_type": "VAEDecode", "inputs": {"samples": ["9", 0], "vae": ["3", 0]}}
    g["11"] = {"class_type": "SaveImage", "inputs": {"images": ["10", 0], "filename_prefix": "mochi_" + job["name"]}}
    return g, prompt, neg


def run_one(base, job, force=False):
    out_dir = os.path.join(ASSETS_DIR, job["subdir"])
    os.makedirs(out_dir, exist_ok=True)
    out_path = os.path.join(out_dir, job["name"] + ".png")
    if os.path.exists(out_path) and not force:
        print(f"[skip] {job['name']} already exists -> {out_path}", flush=True)
        return out_path

    g, prompt, neg = build_graph(job)
    t0 = time.time()
    try:
        resp = post_json(base, "/prompt", {"prompt": g, "client_id": str(uuid.uuid4())})
    except urllib.error.HTTPError as e:
        raise RuntimeError(f"POST /prompt HTTP {e.code}: {e.read().decode('utf-8', 'replace')[:800]}")

    pid = resp["prompt_id"]
    while True:
        hist = get_json(base, "/history/" + pid)
        if pid in hist:
            entry = hist[pid]
            st = entry.get("status", {})
            if st.get("status_str") == "error":
                raise RuntimeError(f"ComfyUI execution error: {json.dumps(st.get('messages', [])[-1:], ensure_ascii=False)[:800]}")
            imgs = []
            for node_out in entry.get("outputs", {}).values():
                for im in node_out.get("images", []):
                    imgs.append(im)
            if not imgs:
                raise RuntimeError("No output images in history entry")
            im = imgs[0]
            q = urllib.parse.urlencode({"filename": im["filename"], "subfolder": im.get("subfolder", ""), "type": im.get("type", "output")})
            data = urllib.request.urlopen(f"{base}/view?{q}", timeout=120).read()
            with open(out_path, "wb") as f:
                f.write(data)
            # 同步保存 prompt 元数据，便于后续复现/微调
            meta_path = out_path[:-4] + ".json"
            with open(meta_path, "w", encoding="utf-8") as f:
                json.dump({"name": job["name"], "seed": job["seed"], "size": job["size"],
                           "loras": job.get("loras", LORAS_BASE), "prompt": prompt, "negative": neg,
                           "elapsed_sec": round(time.time() - t0, 1)}, f, ensure_ascii=False, indent=2)
            print(f"[ok] {job['name']} ({round(time.time() - t0, 1)}s, seed={job['seed']}) -> {out_path}", flush=True)
            return out_path
        time.sleep(1.5)
        if time.time() - t0 > 600:
            raise TimeoutError(f"Job {job['name']} timeout after 600s")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default=HOST_DEFAULT)
    ap.add_argument("--only", default="", help="逗号分隔的任务名")
    ap.add_argument("--all", action="store_true")
    ap.add_argument("--list", action="store_true")
    ap.add_argument("--force", action="store_true", help="已存在的同名文件也强制重出")
    a = ap.parse_args()

    if a.list:
        for j in JOBS:
            print(f"{j['name']:16s} {j['size'][0]}x{j['size'][1]} seed={j['seed']} -> {j['subdir']}/")
        return 0

    selected = JOBS
    if a.only:
        wanted = {x.strip() for x in a.only.split(",") if x.strip()}
        selected = [j for j in JOBS if j["name"] in wanted]
        missing = wanted - {j["name"] for j in selected}
        if missing:
            print("Unknown job names:", sorted(missing), file=sys.stderr)
            return 2
    elif not a.all:
        print("Specify --all or --only name1,name2 (or --list)", file=sys.stderr)
        return 2

    for j in selected:
        run_one(a.host, j, force=a.force)
    return 0


if __name__ == "__main__":
    sys.exit(main())
