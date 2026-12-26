# -*- coding: utf-8 -*-
"""从本机通达信名称文件 + pypinyin 生成语音股票校正词库（assets）。

输出（外置词库目录，不打包进 APK）：
  C:/Users/lee/.workbuddy-ai/tdx_scans/voice_dict/voice_stock_dict.txt  名称<TAB>全拼
  C:/Users/lee/.workbuddy-ai/tdx_scans/voice_dict/voice_pinyin.txt      汉字<TAB>py1|py2...
生成后自动 adb push 到手机 /sdcard/Documents/rime/（连了手机时），
在设置页点「重载词库」即可生效，无需重编 APK。
"""
import os
import re
import subprocess
import sys

sys.path.insert(0, r'C:\Users\lee\.workbuddy-ai\tdx_scans')
import tdx_names
import pypinyin.pinyin_dict as pd
from pypinyin import lazy_pinyin, Style

ROOT = r'C:\Users\lee\.workbuddy-ai\tdx_scans\voice_dict'
ADB = r'G:\android-dev\sdk\platform-tools\adb.exe'
PHONE_DIR = '/sdcard/Documents/rime/'

TONE_MAP = {ord(a): b for a, b in zip(
    'āáǎàēéěèīíǐìōóǒòūúǔùǖǘǚǜüńňǹ',
    'aaaaeeeeiiiioooouuuuvvvvvnnn'
)}


def plain(s):
    return s.translate(TONE_MAP).lower()


def is_a_share(code):
    return (code.startswith(('600', '601', '603', '605', '688', '689',
                             '000', '001', '002', '003', '300', '301'))
            or code.startswith(('43', '83', '87', '920')))


BAD = ('ETF', '板块', '指数', '上证', '深证', '基本', '信用', '基金',
       '国债', '企业债', '转债', 'LOF', 'REIT')


def build_stock_dict():
    raw = tdx_names.load_names()
    stocks = {}
    for code, name in raw.items():
        if not is_a_share(code) or not name:
            continue
        n = re.sub(r'^\*?ST', '', name).replace(' ', '')
        if any(b in n for b in BAD):
            continue
        if not re.fullmatch(r'[\u4e00-\u9fff]{2,8}', n):
            continue
        stocks[n] = code
    lines = []
    for name in sorted(stocks, key=lambda s: (-len(s), s)):
        py = lazy_pinyin(name, style=Style.NORMAL)
        lines.append(name + '\t' + ' '.join(plain(p) for p in py))
    out = os.path.join(ROOT, 'voice_stock_dict.txt')
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write('\n'.join(lines) + '\n')
    return len(lines), out


def build_pinyin_table():
    lines = []
    for cp, val in sorted(pd.pinyin_dict.items()):
        if not (0x4E00 <= cp <= 0x9FFF):
            continue
        pys = []
        for p in val.split(','):
            p = plain(p.strip())
            if p and p not in pys:
                pys.append(p)
        if pys:
            lines.append(chr(cp) + '\t' + '|'.join(pys))
    out = os.path.join(ROOT, 'voice_pinyin.txt')
    with open(out, 'w', encoding='utf-8', newline='\n') as f:
        f.write('\n'.join(lines) + '\n')
    return len(lines), out


if __name__ == '__main__':
    os.makedirs(ROOT, exist_ok=True)
    n1, p1 = build_stock_dict()
    n2, p2 = build_pinyin_table()
    print('stock entries:', n1, os.path.getsize(p1), 'bytes ->', p1)
    print('pinyin chars :', n2, os.path.getsize(p2), 'bytes ->', p2)
    try:
        for p in (p1, p2):
            r = subprocess.run([ADB, 'push', p, PHONE_DIR + os.path.basename(p)],
                               capture_output=True, text=True, timeout=30)
            print(r.stdout.strip() or r.stderr.strip())
        print('pushed to phone; 在中文2 设置→语音→股票名称校正 点「重载词库」即可生效')
    except Exception as e:
        print('adb push skipped:', e)
