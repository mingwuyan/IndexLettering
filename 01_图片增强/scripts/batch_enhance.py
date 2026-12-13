import cv2, numpy as np, onnxruntime as ort, time, sys, glob, os

MODEL = '/tmp/manga-enhance/anime_fp32.onnx'
SCALE = 2
TILE = 256
PAD = 16

sess = ort.InferenceSession(MODEL, providers=['CPUExecutionProvider'])
INPUT_NAME = sess.get_inputs()[0].name
OUTPUT_NAME = sess.get_outputs()[0].name

def enhance(input_path, output_path):
    img = cv2.imread(input_path)
    h, w = img.shape[:2]
    result = np.zeros((h*SCALE, w*SCALE, 3), dtype=np.float32)
    weight = np.zeros((h*SCALE, w*SCALE, 1), dtype=np.float32)
    for y in range(0, h, TILE - PAD*2):
        for x in range(0, w, TILE - PAD*2):
            y0, y1 = y, min(y+TILE, h)
            x0, x1 = x, min(x+TILE, w)
            tile = img[y0:y1, x0:x1]
            t = tile.astype(np.float32) / 255.0
            t = cv2.cvtColor(t, cv2.COLOR_BGR2RGB)
            t = np.transpose(t, (2, 0, 1))[None, ...]
            o = sess.run([OUTPUT_NAME], {INPUT_NAME: t})[0][0]
            o = np.transpose(o, (1, 2, 0))
            o = cv2.cvtColor(o, cv2.COLOR_RGB2BGR)
            o = np.clip(o, 0, 1)
            oy0, oy1 = y0*SCALE, y1*SCALE
            ox0, ox1 = x0*SCALE, x1*SCALE
            oh, ow = oy1-oy0, ox1-ox0
            o = cv2.resize(o, (ow, oh), interpolation=cv2.INTER_LINEAR)
            edge = PAD*SCALE
            wy = np.ones(oh, dtype=np.float32); wx = np.ones(ow, dtype=np.float32)
            if oh > edge*2:
                wy[:edge] = np.linspace(0,1,edge); wy[-edge:] = np.linspace(1,0,edge)
            if ow > edge*2:
                wx[:edge] = np.linspace(0,1,edge); wx[-edge:] = np.linspace(1,0,edge)
            wm = (wy[:,None]*wx[None,:])[:,:,None]
            result[oy0:oy1, ox0:ox1] += o * wm
            weight[oy0:oy1, ox0:ox1] += wm
    result = result / np.maximum(weight, 1e-6)
    cv2.imwrite(output_path, np.clip(result*255, 0, 255).astype(np.uint8))

if __name__ == '__main__':
    src_dir, dst_dir = sys.argv[1], sys.argv[2]
    limit = int(sys.argv[3]) if len(sys.argv) > 3 else 0
    os.makedirs(dst_dir, exist_ok=True)
    files = sorted(glob.glob(os.path.join(src_dir, '*.jpg')))
    if limit: files = files[:limit]
    print(f'增强 {len(files)} 张图 → {dst_dir}', flush=True)
    t0 = time.time()
    for i, f in enumerate(files):
        outpath = os.path.join(dst_dir, os.path.basename(f))
        enhance(f, outpath)
        if (i+1) % 10 == 0 or i == 0:
            print(f'  [{i+1}/{len(files)}] {os.path.basename(f)} 累计{time.time()-t0:.0f}s', flush=True)
    print(f'全部完成 {time.time()-t0:.0f}s', flush=True)
