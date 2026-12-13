import sys, time
from pathlib import Path
from opencc import OpenCC

ROOT = Path('/tmp/comitrans')
sys.path[:0] = [str(ROOT), str(ROOT / 'comic-translate-ai/main')]
from comic_translator_pipeline import ComicTranslatorPipeline

AI = ROOT / 'comic-translate-ai'
CN = AI / 'font_file' / 'CN'
font_map = {
    'dialogue': str(CN/'special/LXGWWenKai-Regular.ttf'),
    'bold_dialogue': str(CN/'SourceHanSansSC-Heavy-2.otf'),
    'narration': str(CN/'SourceHanSerifCN-Regular-1.otf'),
    'handwriting': str(CN/'setofont.ttf'),
    'sfx': str(CN/'special/SmileySans-Oblique.ttf'),
    'whisper': str(CN/'special/KleeOne-Regular.ttf'),
    'thought': str(CN/'SourceHanSansSC-Medium-2.otf'),
    'title': str(CN/'SourceHanSansSC-Heavy-2.otf'),
}
print('初始化...')
pipeline = ComicTranslatorPipeline(
    det_model_path=str(AI/'models/split-detector/detector-v4-s_int8.onnx'),
    lama_path=str(AI/'models/manga-lama/lama-manga-dynamic.onnx'),
    font_map=font_map, font_size=22, use_gpu=False,
    ocr_backend='auto', ocr_config={'source_language':'ja'},
    api_base_url='https://placeholder.invalid/v1', api_key='x',
    translation_model='offline', target_language='zh-Hans', watermark_enabled=False,
)
cc = OpenCC('t2s')
def t2s(texts, img):
    result=[]
    for t in texts:
        txt=t.get('text','') if isinstance(t,dict) else str(t)
        print(f'  OCR: {txt[:50]}')
        simp=cc.convert(txt)
        if isinstance(t,dict): d=dict(t); d['text']=simp; result.append(d)
        else: result.append(simp)
    return result
pipeline.translate_page_batch=t2s

print('处理增强后的 000.jpg...')
t0=time.time()
pipeline.process_comic_page('/tmp/twins_enhanced/000.jpg','/tmp/test_001_t2s.jpg')
print(f'完成 {time.time()-t0:.0f}s')
