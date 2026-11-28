# -*- coding: utf-8 -*-
import os
import shutil
import subprocess
import threading
import json
from concurrent.futures import ThreadPoolExecutor, as_completed

IMAGE_EXTS = {'.jpg', '.jpeg', '.png', '.webp', '.bmp', '.gif'}
JPEG_EXTS = {'.jpg', '.jpeg'}
# GPU 硬件加速支持好的格式 (PNG 用 GPU 解码无明显收益)
GPU_ACCEL_EXTS = {'.jpg', '.jpeg', '.webp', '.bmp'}

CONFIG_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'compress_config.json')

DEFAULT_CONFIG = {
    'src_dir': '',
    'dst_dir': '',
    'ffmpeg_path': 'ffmpeg.exe',
    'oxipng_path': '',
    'quality': 80,
    'suffix': '_compressed',
    'keep_structure': True,
    'use_gpu': False,
    'use_oxipng': True,
    'png_to_jpeg': False,
    'workers': 8,
}


def load_config():
    if os.path.exists(CONFIG_FILE):
        try:
            with open(CONFIG_FILE, 'r', encoding='utf-8') as f:
                cfg = json.load(f)
            for k, v in DEFAULT_CONFIG.items():
                cfg.setdefault(k, v)
            return cfg
        except Exception:
            pass
    return dict(DEFAULT_CONFIG)


def save_config(cfg):
    with open(CONFIG_FILE, 'w', encoding='utf-8') as f:
        json.dump(cfg, f, ensure_ascii=False, indent=2)


def find_image_dirs(root):
    """扫描源目录，找到包含图片的目录，返回 [(文件夹名, 目录路径), ...]
    支持两种情况：
    1. 源目录下有多个子文件夹（漫画文件夹）
    2. 源目录本身直接包含图片
    """
    results = []
    
    # 先检查源目录本身是否包含图片 (排除目录名伪装成图片的情况)
    has_images_in_root = any(
        os.path.isfile(os.path.join(root, f))
        and os.path.splitext(f)[1].lower() in IMAGE_EXTS
        for f in os.listdir(root)
    )
    if has_images_in_root:
        # 源目录本身包含图片，直接返回源目录
        results.append((os.path.basename(root), root))
        return results
    
    # 扫描子文件夹
    for top_name in os.listdir(root):
        top_path = os.path.join(root, top_name)
        if not os.path.isdir(top_path):
            continue
        for dirpath, _dirnames, filenames in os.walk(top_path):
            has_images = any(
                os.path.splitext(f)[1].lower() in IMAGE_EXTS for f in filenames
            )
            if has_images:
                results.append((top_name, dirpath))
    return results


def check_nvjpeg(ffmpeg_path):
    try:
        result = subprocess.run(
            [ffmpeg_path, '-hide_banner', '-encoders'],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            timeout=10, text=True,
        )
        return 'nvjpeg' in result.stdout
    except Exception:
        return False


def check_oxipng(oxipng_path):
    """检查 oxipng 是否可用"""
    try:
        result = subprocess.run(
            [oxipng_path, '--version'],
            stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            timeout=5, text=True,
        )
        return result.returncode == 0
    except Exception:
        return False


def compress_png_oxipng(oxipng_path, src, dst, quality):
    """使用 oxipng 压缩 PNG（无损压缩，效果更好）"""
    # oxipng 的优化级别 1-6，数值越高压缩越好但越慢
    # quality 1-100 映射到 level 1-4
    level = max(1, min(4, int(quality / 25)))
    
    cmd = [oxipng_path, '-o', str(level), '-q', '--out', dst, src]
    result = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=60)
    return result.returncode == 0 and os.path.exists(dst) and os.path.getsize(dst) > 0


def quality_to_pillow(quality):
    """直接返回质量值 (1-100)"""
    return max(1, min(100, int(quality)))

def compress_pillow(src, dst, ext, quality, oxipng_path=None, png_to_jpeg=False):
    """Pillow 压缩: 零进程开销，内存中直接操作
    
    对于 PNG：
    - 如果 png_to_jpeg=True，转换为 JPEG 格式
    - 否则如果 oxipng 可用则使用 oxipng 进行更好的无损压缩
    - 回退到 Pillow PNG 压缩
    """
    from PIL import Image

    img = Image.open(src)
    ext = ext.lower()

    if ext in JPEG_EXTS:
        if img.mode in ('RGBA', 'P'):
            img = img.convert('RGB')
        img.save(dst, 'JPEG', quality=quality_to_pillow(quality), optimize=True)
        img.close()
    elif ext == '.png':
        if png_to_jpeg:
            # PNG 转 JPEG
            if img.mode in ('RGBA', 'P'):
                # 创建白色背景
                background = Image.new('RGB', img.size, (255, 255, 255))
                if img.mode == 'RGBA':
                    background.paste(img, mask=img.split()[3])  # 使用 alpha 通道作为 mask
                else:
                    background.paste(img)
                img.close()
                img = background
            else:
                img = img.convert('RGB')
            # 修改输出文件扩展名为 .jpg
            dst_jpg = os.path.splitext(dst)[0] + '.jpg'
            img.save(dst_jpg, 'JPEG', quality=quality_to_pillow(quality), optimize=True)
            img.close()
            # 如果原目标是 PNG 文件，删除它（因为我们已经保存为 JPG）
            if dst != dst_jpg and os.path.exists(dst):
                try:
                    os.remove(dst)
                except OSError:
                    pass
        else:
            img.close()
            # PNG: 优先使用 oxipng（无损压缩效果更好）
            if oxipng_path and os.path.isfile(oxipng_path):
                if compress_png_oxipng(oxipng_path, src, dst, quality):
                    return
            # 回退到 Pillow
            img = Image.open(src)
            img.save(dst, 'PNG', optimize=True, compression_level=6)
            img.close()
    elif ext == '.gif':
        if getattr(img, 'is_animated', False):
            # 多帧(动态) GIF: 原样复制，不做压缩
            img.close()
            shutil.copy2(src, dst)
        else:
            # 单帧 GIF: 无损重编码（优化调色板）后输出
            img.save(dst, 'GIF', optimize=True)
            img.close()
    elif ext == '.webp':
        img.save(dst, 'WEBP', quality=quality_to_pillow(quality))
        img.close()
    elif ext == '.bmp':
        img.save(dst, 'BMP')
        img.close()
    else:
        img.save(dst)
        img.close()


def compress_folder_gpu(ffmpeg_path, img_dir, out_dir, files, quality,
                        nvjpeg_available, oxipng_path=None, png_to_jpeg=False, workers=8, log_func=None):
    """GPU 模式: JPEG/WebP/BMP 用 ffmpeg concat 流式处理，PNG 用 Pillow/oxipng 多线程
    
    如果 png_to_jpeg=True，PNG 转换为 JPEG 格式
    """
    def log(msg):
        if log_func:
            log_func(msg)

    # 按格式分流: GPU 加速格式 vs Pillow 处理格式
    gpu_files = []  # 交给 ffmpeg concat 流式处理
    pillow_files = []  # 交给 Pillow (PNG 等)

    for fname in files:
        ext = os.path.splitext(fname)[1].lower()
        if ext in GPU_ACCEL_EXTS:
            gpu_files.append(fname)
        else:
            pillow_files.append(fname)

    skip = 0
    gpu_success = 0
    gpu_fail = 0
    pillow_success = 0
    pillow_fail = 0

    # === 1. GPU concat 流式处理 JPEG/WebP/BMP ===
    gpu_todo = []
    for fname in sorted(gpu_files):
        dst_path = os.path.join(out_dir, fname)
        if os.path.exists(dst_path) and os.path.getsize(dst_path) > 0:
            skip += 1
        else:
            gpu_todo.append(fname)

    if gpu_todo:
        concat_file = os.path.join(out_dir, '_gpu_concat.txt')
        try:
            with open(concat_file, 'w', encoding='utf-8') as f:
                for fname in gpu_todo:
                    src_path = os.path.join(img_dir, fname)
                    escaped = src_path.replace("'", "'\\''")
                    f.write("file '{}'\n".format(escaped))
                    f.write("duration 0.04\n")

            cmd = [ffmpeg_path, '-y',
                   '-hwaccel', 'cuda', '-hwaccel_output_format', 'cuda',
                   '-f', 'concat', '-safe', '0', '-i', concat_file]

            if nvjpeg_available:
                # nvjpeg compression_quality 范围 1-100
                cmd += ['-c:v', 'nvjpeg', '-compression_quality', str(quality)]
            else:
                # ffmpeg q:v 范围 1-31，数值越小质量越高
                # quality 1-100 映射到 q:v 31-1
                qv = max(1, min(31, 31 - int((quality - 1) * 30 / 99)))
                cmd += ['-q:v', str(qv)]

            tmp_pattern = os.path.join(out_dir, '_gpu_tmp_%05d.jpg')
            cmd.append(tmp_pattern)

            result = subprocess.run(
                cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=300,
            )

            if result.returncode != 0:
                err_msg = result.stderr.decode('utf-8', errors='replace')[-300:]
                log(f"  [GPU] concat 失败，回退 Pillow: {err_msg}")
                # 回退: Pillow 多线程处理
                fallback_todo = []
                for fname in gpu_todo:
                    fallback_todo.append((os.path.join(img_dir, fname),
                                          os.path.join(out_dir, fname),
                                          os.path.splitext(fname)[1], quality, oxipng_path, png_to_jpeg))
                with ThreadPoolExecutor(max_workers=workers) as pool:
                    futures = [pool.submit(process_single_pillow, args) for args in fallback_todo]
                    for future in as_completed(futures):
                        r = future.result()
                        if r[0] == 'success':
                            pillow_success += 1
                        else:
                            pillow_fail += 1
            else:
                # 重命名临时文件
                for i, fname in enumerate(gpu_todo):
                    tmp_path = os.path.join(out_dir, '_gpu_tmp_{:05d}.jpg'.format(i + 1))
                    dst_path = os.path.join(out_dir, fname)
                    ext = os.path.splitext(fname)[1].lower()

                    if not (os.path.exists(tmp_path) and os.path.getsize(tmp_path) > 0):
                        gpu_fail += 1
                        if os.path.exists(tmp_path):
                            os.remove(tmp_path)
                        continue

                    if ext in JPEG_EXTS:
                        try:
                            os.rename(tmp_path, dst_path)
                            gpu_success += 1
                        except Exception:
                            gpu_fail += 1
                            os.remove(tmp_path)
                    else:
                        # WebP/BMP 需转回原格式
                        try:
                            from PIL import Image
                            img = Image.open(tmp_path)
                            if ext == '.webp':
                                img.save(dst_path, 'WEBP', quality=quality_to_pillow(quality))
                            else:
                                img.save(dst_path)
                            img.close()
                            os.remove(tmp_path)
                            gpu_success += 1
                        except Exception:
                            try:
                                os.rename(tmp_path, dst_path)
                                gpu_success += 1
                            except Exception:
                                gpu_fail += 1
                                if os.path.exists(tmp_path):
                                    os.remove(tmp_path)
        finally:
            for cleanup in [concat_file] + [os.path.join(out_dir, f) for f in os.listdir(out_dir) if f.startswith('_gpu_tmp_')]:
                if os.path.exists(cleanup):
                    try:
                        os.remove(cleanup)
                    except OSError:
                        pass

    # === 2. Pillow 多线程处理 PNG 等 ===
    pillow_todo = []
    for fname in pillow_files:
        dst_path = os.path.join(out_dir, fname)
        ext = os.path.splitext(fname)[1].lower()
        
        # PNG 转 JPEG 时，检查 .jpg 文件是否存在
        if ext == '.png' and png_to_jpeg:
            dst_check = os.path.splitext(dst_path)[0] + '.jpg'
        else:
            dst_check = dst_path
        
        if os.path.exists(dst_check) and os.path.getsize(dst_check) > 0:
            skip += 1
        else:
            pillow_todo.append((os.path.join(img_dir, fname), dst_path,
                                os.path.splitext(fname)[1], quality, oxipng_path, png_to_jpeg))

    if pillow_todo:
        with ThreadPoolExecutor(max_workers=workers) as pool:
            futures = [pool.submit(process_single_pillow, args) for args in pillow_todo]
            for future in as_completed(futures):
                result = future.result()
                if result[0] == 'success':
                    pillow_success += 1
                else:
                    pillow_fail += 1
                    log(f"  [失败] {os.path.basename(result[1])}: {result[2]}")

    total_success = gpu_success + pillow_success
    total_fail = gpu_fail + pillow_fail

    if gpu_todo and gpu_success > 0:
        log(f"  GPU concat: {gpu_success} 成功")
    if pillow_todo or (gpu_todo and gpu_fail > 0 and pillow_success > 0):
        log(f"  Pillow: {pillow_success} 成功")

    return skip, total_success, total_fail


def process_single_pillow(args):
    src_path, dst_path, ext, quality, oxipng_path, png_to_jpeg = args
    try:
        compress_pillow(src_path, dst_path, ext, quality, oxipng_path, png_to_jpeg)
        # PNG 转 JPEG 时，检查 .jpg 文件是否存在
        if ext.lower() == '.png' and png_to_jpeg:
            dst_check = os.path.splitext(dst_path)[0] + '.jpg'
        else:
            dst_check = dst_path
        if os.path.exists(dst_check) and os.path.getsize(dst_check) > 0:
            return ('success', src_path, dst_check)
        return ('fail', src_path, '输出为空')
    except Exception as e:
        if os.path.exists(dst_path):
            try:
                os.remove(dst_path)
            except OSError:
                pass
        return ('exception', src_path, str(e))


def run_compress(cfg, log_func=None, progress_func=None, stop_event=None):
    def log(msg):
        if log_func:
            log_func(msg)

    src_dir = cfg['src_dir']
    dst_dir = cfg['dst_dir']
    ffmpeg_path = cfg['ffmpeg_path']
    oxipng_path = cfg.get('oxipng_path', '')
    quality = cfg['quality']
    suffix = cfg['suffix']
    use_gpu = cfg.get('use_gpu', False)
    use_oxipng = cfg.get('use_oxipng', True)
    png_to_jpeg = cfg.get('png_to_jpeg', False)
    workers = cfg.get('workers', 8)

    if not os.path.isdir(src_dir):
        log(f"[错误] 源目录不存在: {src_dir}")
        return

    try:
        from PIL import Image  # noqa
        has_pillow = True
    except ImportError:
        has_pillow = False

    if not has_pillow:
        log("[错误] 需要 Pillow 库，请运行: pip install Pillow")
        return

    # 检测 oxipng
    oxipng_available = False
    log("[检测] GIF 策略: 单帧压缩输出 / 多帧(动态)原样复制")
    if png_to_jpeg:
        log("[检测] PNG 转 JPEG 已启用，PNG 将转换为 JPEG 格式")
    elif use_oxipng and oxipng_path and os.path.isfile(oxipng_path):
        oxipng_available = check_oxipng(oxipng_path)
        if oxipng_available:
            log(f"[检测] oxipng 可用，PNG 将使用 oxipng 进行更好的无损压缩")
        else:
            log(f"[检测] oxipng 不可用，PNG 将使用 Pillow 压缩")
    elif not use_oxipng:
        log("[检测] oxipng 已禁用，PNG 将使用 Pillow 压缩")
    else:
        log("[检测] oxipng 未配置，PNG 将使用 Pillow 压缩")

    nvjpeg_available = False
    if use_gpu:
        if not os.path.isfile(ffmpeg_path):
            log(f"[错误] ffmpeg 不存在: {ffmpeg_path}")
            return
        log("[检测] 正在检测 NVIDIA GPU 编码支持...")
        nvjpeg_available = check_nvjpeg(ffmpeg_path)
        if nvjpeg_available:
            log("[检测] nvjpeg 编码器可用，JPEG 使用 GPU 流式编解码")
        else:
            log("[检测] nvjpeg 不可用，GPU 仅解码加速")
        log("[策略] GPU: JPEG/WebP/BMP → ffmpeg concat 流式 | PNG → oxipng/Pillow")
    else:
        log(f"[配置] CPU 模式 (Pillow 多线程)，并发数: {workers}")

    os.makedirs(dst_dir, exist_ok=True)
    dirs = find_image_dirs(src_dir)
    if not dirs:
        log("[信息] 未找到含图片的文件夹")
        return

    total_dirs = len(dirs)
    log(f"[信息] 共发现 {total_dirs} 个图片目录，开始处理...")

    g_success = g_skip = g_fail = 0

    for idx, (top_name, img_dir) in enumerate(dirs, 1):
        if stop_event and stop_event.is_set():
            log("\n[已停止] 用户中断")
            break

        out_folder = f"{top_name}{suffix}"
        out_dir = os.path.join(dst_dir, out_folder)
        os.makedirs(out_dir, exist_ok=True)

        # 计算相对路径（用于嵌套子文件夹的情况）
        # 如果 img_dir == src_dir，说明源目录本身包含图片，rel = '.'
        if img_dir == src_dir:
            rel = '.'
        else:
            rel = os.path.relpath(img_dir, os.path.join(src_dir, top_name))
        
        if rel != '.':
            out_dir = os.path.join(dst_dir, out_folder, rel)
            os.makedirs(out_dir, exist_ok=True)

        log(f"\n[{idx}/{total_dirs}] {top_name} -> {out_folder}")

        files = [f for f in os.listdir(img_dir)
                 if os.path.isfile(os.path.join(img_dir, f))
                 and os.path.splitext(f)[1].lower() in IMAGE_EXTS]
        if not files:
            log("  (无图片，跳过)")
            continue

        if use_gpu:
            skip, success, fail = compress_folder_gpu(
                ffmpeg_path, img_dir, out_dir, files, quality,
                nvjpeg_available, oxipng_path=oxipng_path, png_to_jpeg=png_to_jpeg, workers=workers, log_func=log,
            )
            log(f"  进度: {skip + success + fail}/{len(files)} (成功:{success} 跳过:{skip} 失败:{fail})")
        else:
            todo = []
            skip = 0
            for fname in files:
                src_path = os.path.join(img_dir, fname)
                dst_path = os.path.join(out_dir, fname)
                ext = os.path.splitext(fname)[1].lower()
                
                # PNG 转 JPEG 时，检查 .jpg 文件是否存在
                if ext == '.png' and png_to_jpeg:
                    dst_check = os.path.splitext(dst_path)[0] + '.jpg'
                else:
                    dst_check = dst_path
                
                if os.path.exists(dst_check) and os.path.getsize(dst_check) > 0:
                    skip += 1
                else:
                    todo.append((src_path, dst_path, os.path.splitext(fname)[1], quality, 
                                 oxipng_path if oxipng_available else None, png_to_jpeg))

            success = 0
            fail = 0

            if todo:
                with ThreadPoolExecutor(max_workers=workers) as pool:
                    futures = {pool.submit(process_single_pillow, args): args for args in todo}
                    completed = 0
                    for future in as_completed(futures):
                        if stop_event and stop_event.is_set():
                            pool.shutdown(wait=False, cancel_futures=True)
                            break
                        result = future.result()
                        completed += 1
                        if result[0] == 'success':
                            success += 1
                        else:
                            fail += 1
                            log(f"  [失败] {os.path.basename(result[1])}: {result[2]}")

                        if completed % 50 == 0 or completed == len(todo):
                            log(f"  进度: {completed + skip}/{len(files)} (成功:{success} 跳过:{skip} 失败:{fail})")

                        if progress_func:
                            progress_func(idx, total_dirs, completed + skip, len(files))

        log(f"  完成: 成功 {success}, 跳过(已存在) {skip}, 失败 {fail}")
        g_success += success
        g_skip += skip
        g_fail += fail

        if progress_func:
            progress_func(idx, total_dirs, len(files), len(files))

    log(f"\n========== 全部完成 ==========")
    log(f"总成功: {g_success}")
    log(f"总跳过: {g_skip}")
    log(f"总失败: {g_fail}")


# ===================== GUI =====================
def run_gui():
    import tkinter as tk
    from tkinter import filedialog, ttk, messagebox

    cfg = load_config()

    root = tk.Tk()
    root.title("图片压缩工具")
    root.geometry("720x800")
    root.resizable(True, True)

    style = ttk.Style()
    try:
        style.theme_use('vista')
    except Exception:
        pass

    # --- 配置区 ---
    frm = ttk.LabelFrame(root, text="配置", padding=10)
    frm.pack(fill='x', padx=10, pady=5)

    entries = {}

    def make_row(parent, label, key, is_file=False, is_dir=False, row=0):
        ttk.Label(parent, text=label).grid(row=row, column=0, sticky='w', pady=3)
        var = tk.StringVar(value=cfg.get(key, ''))
        ent = ttk.Entry(parent, textvariable=var, width=50)
        ent.grid(row=row, column=1, sticky='ew', pady=3, padx=(5, 0))
        entries[key] = var

        def browse():
            if is_file:
                p = filedialog.askopenfilename(title=f"选择{label}")
            else:
                p = filedialog.askdirectory(title=f"选择{label}")
            if p:
                var.set(p)

        ttk.Button(parent, text="浏览", width=6, command=browse).grid(row=row, column=2, padx=(5, 0), pady=3)

    make_row(frm, "源目录:", 'src_dir', is_dir=True, row=0)
    make_row(frm, "输出目录:", 'dst_dir', is_dir=True, row=1)
    make_row(frm, "FFmpeg路径:", 'ffmpeg_path', is_file=True, row=2)
    make_row(frm, "oxipng路径:", 'oxipng_path', is_file=True, row=3)

    row4 = ttk.Frame(frm)
    row4.grid(row=4, column=0, columnspan=3, sticky='ew', pady=5)

    ttk.Label(row4, text="压缩质量:").pack(side='left')
    quality_var = tk.IntVar(value=cfg.get('quality', 80))
    quality_scale = ttk.Scale(row4, from_=1, to=100, variable=quality_var,
                              orient='horizontal', length=200)
    quality_scale.pack(side='left', padx=(5, 5))
    quality_label = ttk.Label(row4, text="80%", width=5)
    quality_label.pack(side='left')
    
    def update_quality_label(*args):
        quality_label.config(text=f"{quality_var.get()}%")
    quality_var.trace_add('write', update_quality_label)
    
    ttk.Label(row4, text="(1%=最低质量 100%=最高质量)").pack(side='left', padx=(10, 0))

    row5 = ttk.Frame(frm)
    row5.grid(row=5, column=0, columnspan=3, sticky='ew', pady=3)

    ttk.Label(row5, text="输出后缀:").pack(side='left')
    suffix_var = tk.StringVar(value=cfg.get('suffix', '_compressed'))
    ttk.Entry(row5, textvariable=suffix_var, width=20).pack(side='left', padx=(5, 0))
    ttk.Label(row5, text="(如 ABC → ABC_3fui)").pack(side='left', padx=(10, 0))

    row6 = ttk.Frame(frm)
    row6.grid(row=6, column=0, columnspan=3, sticky='ew', pady=3)

    gpu_var = tk.BooleanVar(value=cfg.get('use_gpu', False))
    ttk.Checkbutton(row6, text="使用显卡加速 (NVIDIA CUDA)", variable=gpu_var).pack(side='left')
    ttk.Label(row6, text="  RTX 系列显卡", foreground='gray').pack(side='left', padx=(10, 0))

    row7 = ttk.Frame(frm)
    row7.grid(row=7, column=0, columnspan=3, sticky='ew', pady=3)

    oxipng_var = tk.BooleanVar(value=cfg.get('use_oxipng', True))
    ttk.Checkbutton(row7, text="使用 oxipng 压缩 PNG", variable=oxipng_var).pack(side='left')
    ttk.Label(row7, text="  (无损压缩，效果更好)", foreground='gray').pack(side='left', padx=(10, 0))

    row8 = ttk.Frame(frm)
    row8.grid(row=8, column=0, columnspan=3, sticky='ew', pady=3)

    png_to_jpeg_var = tk.BooleanVar(value=cfg.get('png_to_jpeg', False))
    ttk.Checkbutton(row8, text="PNG 转 JPEG", variable=png_to_jpeg_var).pack(side='left')
    ttk.Label(row8, text="  (透明背景用白色填充)", foreground='gray').pack(side='left', padx=(10, 0))

    row9 = ttk.Frame(frm)
    row9.grid(row=9, column=0, columnspan=3, sticky='ew', pady=3)

    ttk.Label(row9, text="并发数:").pack(side='left')
    workers_var = tk.IntVar(value=cfg.get('workers', 8))
    ttk.Spinbox(row9, from_=1, to=16, textvariable=workers_var, width=5).pack(side='left', padx=(5, 10))
    ttk.Label(row9, text="(CPU 模式有效, GPU 模式自动流式)").pack(side='left')

    # 模式说明
    row10 = ttk.Frame(frm)
    row10.grid(row=10, column=0, columnspan=3, sticky='ew', pady=3)

    mode_label = ttk.Label(row10, text="", foreground='#0066cc')
    mode_label.pack(side='left')

    def update_mode_label(*args):
        if png_to_jpeg_var.get():
            png_status = "PNG → JPEG"
        elif oxipng_var.get() and entries.get('oxipng_path') and entries['oxipng_path'].get().strip():
            png_status = "PNG → oxipng"
        else:
            png_status = "PNG → Pillow"
        
        if gpu_var.get():
            mode_label.config(text=f"GPU 模式: JPEG/WebP/BMP → ffmpeg concat | {png_status}")
        else:
            mode_label.config(text=f"CPU 模式: Pillow 多线程 | {png_status}")

    gpu_var.trace_add('write', update_mode_label)
    oxipng_var.trace_add('write', update_mode_label)
    png_to_jpeg_var.trace_add('write', update_mode_label)
    update_mode_label()

    frm.columnconfigure(1, weight=1)

    # --- 按钮 ---
    btn_frm = ttk.Frame(root)
    btn_frm.pack(fill='x', padx=10, pady=5)

    start_btn = ttk.Button(btn_frm, text="▶ 开始压缩")
    start_btn.pack(side='left', padx=(0, 10))

    stop_btn = ttk.Button(btn_frm, text="■ 停止", state='disabled')
    stop_btn.pack(side='left')

    ttk.Label(btn_frm, text="  总进度:").pack(side='left', padx=(20, 0))
    total_progress = ttk.Progressbar(btn_frm, length=200, mode='determinate')
    total_progress.pack(side='left', padx=5)
    total_label = ttk.Label(btn_frm, text="0/0")
    total_label.pack(side='left')

    # --- 日志区 ---
    log_frm = ttk.LabelFrame(root, text="日志", padding=5)
    log_frm.pack(fill='both', expand=True, padx=10, pady=5)

    log_text = tk.Text(log_frm, wrap='word', font=('Consolas', 9))
    scrollbar = ttk.Scrollbar(log_frm, orient='vertical', command=log_text.yview)
    log_text.configure(yscrollcommand=scrollbar.set)
    scrollbar.pack(side='right', fill='y')
    log_text.pack(fill='both', expand=True)

    stop_event = threading.Event()

    def append_log(msg):
        log_text.insert('end', msg + '\n')
        log_text.see('end')

    def update_progress(folder_idx, total_folders, file_idx, total_files):
        total_progress['value'] = (folder_idx / total_folders) * 100 if total_folders else 0
        total_label.config(text=f"{folder_idx}/{total_folders}")

    def start_compress():
        cur_cfg = {
            'src_dir': entries['src_dir'].get().strip(),
            'dst_dir': entries['dst_dir'].get().strip(),
            'ffmpeg_path': entries['ffmpeg_path'].get().strip(),
            'oxipng_path': entries['oxipng_path'].get().strip(),
            'quality': quality_var.get(),
            'suffix': suffix_var.get().strip(),
            'use_gpu': gpu_var.get(),
            'use_oxipng': oxipng_var.get(),
            'png_to_jpeg': png_to_jpeg_var.get(),
            'workers': workers_var.get(),
        }

        if not cur_cfg['src_dir'] or not cur_cfg['dst_dir']:
            messagebox.showwarning("提示", "请选择源目录和输出目录")
            return
        if cur_cfg['use_gpu'] and not cur_cfg['ffmpeg_path']:
            messagebox.showwarning("提示", "GPU 模式需要设置 FFmpeg 路径")
            return

        cfg.update(cur_cfg)
        save_config(cfg)

        start_btn.config(state='disabled')
        stop_btn.config(state='normal')
        log_text.delete('1.0', 'end')
        stop_event.clear()

        def worker():
            try:
                run_compress(cur_cfg, log_func=append_log,
                             progress_func=update_progress,
                             stop_event=stop_event)
            finally:
                root.after(0, lambda: start_btn.config(state='normal'))
                root.after(0, lambda: stop_btn.config(state='disabled'))

        threading.Thread(target=worker, daemon=True).start()

    def stop_compress():
        stop_event.set()
        append_log("[停止中...] 正在等待当前操作完成...")

    start_btn.config(command=start_compress)
    stop_btn.config(command=stop_compress)

    root.mainloop()


if __name__ == '__main__':
    run_gui()
