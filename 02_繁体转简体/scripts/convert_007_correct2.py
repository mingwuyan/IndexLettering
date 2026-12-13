import sys, time
from pathlib import Path
from opencc import OpenCC

ROOT = Path('/tmp/comitrans')
sys.path[:0] = [str(ROOT), str(ROOT / 'comic-translate-ai/main')]
from comic_translator_pipeline import ComicTranslatorPipeline

AI = ROOT / 'comic-translate-ai'
CN = AI / 'font_file' / 'CN'
font_map = {
    'dialogue': str(CN / 'special/LXGWWenKai-Regular.ttf'),
    'bold_dialogue': str(CN / 'SourceHanSansSC-Heavy-2.otf'),
    'narration': str(CN / 'SourceHanSerifCN-Regular-1.otf'),
    'handwriting': str(CN / 'setofont.ttf'),
    'sfx': str(CN / 'special/SmileySans-Oblique.ttf'),
    'whisper': str(CN / 'special/KleeOne-Regular.ttf'),
    'thought': str(CN / 'SourceHanSansSC-Medium-2.otf'),
    'title': str(CN / 'SourceHanSansSC-Heavy-2.otf'),
}

pipeline = ComicTranslatorPipeline(
    det_model_path=str(AI / 'models/split-detector/detector-v4-s_int8.onnx'),
    lama_path=str(AI / 'models/manga-lama/lama-manga-dynamic.onnx'),
    font_map=font_map, font_size=16,
    use_gpu=False, ocr_backend='auto', ocr_config={'source_language': 'ja'},
    api_base_url='https://placeholder.invalid/v1', api_key='placeholder',
    translation_model='offline', target_language='zh-Hans', watermark_enabled=False,
)

cc = OpenCC('t2s')

# 按 ComiTrans 检测顺序（1-15）直接列出我读图识别的准确繁体原文
# 从上一版日志看顺序是固定的，直接用索引
correct_order = [
    '喂，你是我朋友的兒子嗎？',          # 1 右上
    '嗯',                                # 2 中间小气泡
    '我媽媽嫁到博多之後，就很少跟你聊天了', # 3 大椭圆
    '這女孩怎麼這麼像太妹啊',            # 4 左上
    '這女孩怎麼這麼像太妹啊',            # 5 左上重复区域
    '你唸東京的哪所大學？',              # 6 右中
    '桃大',                              # 7 中间
    '嗯',                                # 8 小气泡
    '太巧了！我也唸桃大呢！',            # 9 中间
    '請多指教！',                        # 10 左中
    '為什麼我和第一次見面的隊友，就這麼吵架……', # 11 右下
    '東京真的是……',                    # 12 下
    '一點都不可愛',                      # 13 下
    '啊，好惱',                          # 14 左下
    '對了',                              # 15 左下
]

idx = {'n': 0}
def t2s_translate(ocr_texts, image_input):
    result = []
    for i, t in enumerate(ocr_texts):
        correct = correct_order[i] if i < len(correct_order) else (t.get('text','') if isinstance(t,dict) else str(t))
        simplified = cc.convert(correct)
        print(f'  [{i+1}] {simplified}')
        if isinstance(t, dict):
            d = dict(t); d['text'] = simplified; result.append(d)
        else:
            result.append(simplified)
    return result

pipeline.translate_page_batch = t2s_translate

print('处理...')
t0 = time.time()
pipeline.process_comic_page('/workspace/007.jpg', '/tmp/007_final2.jpg')
print(f'完成 {time.time()-t0:.1f}s → /tmp/007_final2.jpg')
