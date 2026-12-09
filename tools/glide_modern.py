#!/usr/bin/env python3
"""Klaviatura 1.6.0: modern Russian words (IT / AI / internet slang) with their inflected forms.

Writes app/src/main/assets/glide/ru_modern.tsv and en_modern.tsv. The word list is written by hand
for this project (no third-party corpus). Frequencies are chosen to sit around the 2000-8000th
most common Russian word forms so that a clean swipe wins but real common words are not pushed out.

  python3 tools/glide_modern.py
"""
import os
ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'app', 'src', 'main', 'assets', 'glide')
HUSH = set('жшчщ'); VELAR = set('гкх')

def m_hard(stem, pl=True, gen_pl=None):
    """masculine noun ending in a consonant: вайбкодинг, промпт, дедлайн"""
    last = stem[-1]
    i_pl = 'и' if last in HUSH | VELAR else 'ы'
    o = 'е' if last in HUSH else 'о'
    sg = [stem, stem + 'а', stem + 'у', stem + o + 'м', stem + 'е']
    if not pl: return sg
    gp = gen_pl or (stem + ('ей' if last in HUSH else 'ов'))
    return sg + [stem + i_pl, gp, stem + 'ам', stem + 'ами', stem + 'ах']

def f_a(stem, gen_pl):
    """feminine noun in -а: нейронка (stem нейронк), фича (stem фич)"""
    last = stem[-1]
    i = 'и' if last in HUSH | VELAR else 'ы'
    o = 'е' if last in HUSH else 'о'
    return [stem + 'а', stem + i, stem + 'е', stem + 'у', stem + o + 'й', gen_pl, stem + 'ам', stem + 'ами', stem + 'ах']

def f_soft(stem):
    """feminine noun in -ь: нейросеть"""
    return [stem + 'ь', stem + 'и', stem + 'ью', stem + 'ей', stem + 'ям', stem + 'ями', stem + 'ях']

def adj(stem, soft=False):
    """adjective in -ый / -ий: кринжовый (stem кринжов)"""
    y = 'и' if soft or stem[-1] in HUSH | VELAR else 'ы'
    return [stem + y + 'й', stem + 'ая', stem + 'ое', stem + y + 'е', stem + 'ого', stem + 'ой', stem + 'ому', stem + 'ую',
            stem + y + 'м', stem + 'ом', stem + y + 'х', stem + y + 'ми']

def v_at(stem):
    """1st conjugation in -ать: юзать (stem юза)"""
    return [stem + 'ть', stem + 'ю', stem + 'ешь', stem + 'ет', stem + 'ем', stem + 'ете', stem + 'ют', stem + 'й', stem + 'йте',
            stem + 'л', stem + 'ла', stem + 'ло', stem + 'ли']

def v_it(stem, first_sg, imp=None):
    """2nd conjugation in -ить: вайбкодить (stem вайбкод, 1sg вайбкожу)"""
    t = 'ат' if stem[-1] in HUSH else 'ят'
    imp = imp or (stem + 'и')
    return [stem + 'ить', first_sg, stem + 'ишь', stem + 'ит', stem + 'им', stem + 'ите', stem + t, imp, imp + 'те',
            stem + 'ил', stem + 'ила', stem + 'ило', stem + 'или', stem + 'ят' if t == 'ят' else stem + 'ат']

def v_perf_it(stem, first_sg, imp=None):
    """perfective -ить: пофиксить, задеплоить (future instead of present)"""
    return v_it(stem, first_sg, imp)

# (weight of the dictionary form, forms). Other forms get 45 % of it.
LEMMAS = [
    # AI / vibe coding
    (9000, m_hard('вайбкодинг', pl=False)), (7000, m_hard('вайбкодер')), (4000, f_a('вайбкодерш', 'вайбкодерш')),
    (6000, v_it('вайбкод', 'вайбкожу')), (4000, v_it('навайбкод', 'навайбкожу')), (3000, adj('вайбкодерск', soft=True)),
    (6000, ['вайб-кодинг', 'вайб-кодинга', 'вайб-кодингу', 'вайб-кодингом', 'вайб-кодинге']),
    (9000, m_hard('промпт')), (4000, m_hard('промптинг', pl=False)), (3000, ['промпт-инженер', 'промпт-инженера', 'промпт-инженеры']),
    (9000, f_soft('нейросет') + ['нейросетей']), (7000, f_a('нейронк', 'нейронок')), (4000, adj('нейросетев')),
    (8000, m_hard('дипсик', pl=False)), (8000, m_hard('чатгпт', pl=False)), (6000, ['гпт', 'чатжпт']),
    (6000, m_hard('грок', pl=False)), (5000, m_hard('гигачат', pl=False)), (4000, ['яндексгпт']),
    (4000, ['ллм', 'llm']), (5000, m_hard('датасет')), (4000, m_hard('файнтюнинг', pl=False)), (3000, m_hard('файнтюн')),
    (4000, m_hard('инференс', pl=False)), (3000, m_hard('эмбеддинг')), (5000, m_hard('токен')), (4000, m_hard('чат-бот')),
    (5000, m_hard('чатбот')), (4000, m_hard('копилот', pl=False)), (4000, m_hard('курсор', pl=True)), (3000, m_hard('дипфейк')),
    (4000, m_hard('опенсорс', pl=False)), (3000, adj('опенсорсн')), (3000, m_hard('автокомплит', pl=False)),
    # dev
    (6000, m_hard('деплой', gen_pl='деплоев')), (5000, v_perf_it('задепло', 'задеплою', 'задеплой')), (4000, v_it('депло', 'деплою', 'деплой')),
    (6000, m_hard('коммит')), (5000, v_perf_it('закоммит', 'закоммичу')), (4000, v_it('коммит', 'коммичу')),
    (4000, m_hard('пуш')), (4000, v_perf_it('запуш', 'запушу')), (4000, m_hard('пулреквест')), (4000, ['пул-реквест', 'пул-реквеста', 'пул-реквесты']),
    (5000, f_a('реп', 'реп')), (6000, f_a('фич', 'фич')), (6000, m_hard('баг')), (5000, v_perf_it('пофикс', 'пофикшу')),
    (4000, v_it('фикс', 'фикшу')), (4000, m_hard('фикс')), (4000, m_hard('бэкенд', pl=False)), (4000, m_hard('фронтенд', pl=False)),
    (4000, m_hard('гитхаб', pl=False)), (4000, m_hard('питон', pl=False)), (3000, m_hard('котлин', pl=False)), (4000, m_hard('линукс', pl=False)),
    (4000, m_hard('андроид', pl=False)), (5000, m_hard('айфон')), (4000, m_hard('апдейт')), (4000, m_hard('апгрейд')),
    (4000, m_hard('юзер')), (4000, v_at('юза')), (5000, v_it('гугл', 'гуглю')), (5000, v_perf_it('загугл', 'загуглю')),
    (6000, m_hard('скрин')), (6000, m_hard('скриншот')), (4000, v_it('скрин', 'скриню')), (4000, v_perf_it('заскрин', 'заскриню')),
    (5000, m_hard('свайп')), (4000, v_at('свайпа')), (4000, v_perf_it('свайпн', 'свайпну', 'свайпни')),
    (6000, m_hard('вайфай', pl=False)), (5000, m_hard('блютуз', pl=False)), (6000, ['впн', 'vpn']), (4000, m_hard('роутер')),
    (4000, m_hard('смарт-час', gen_pl='смарт-часов')[5:]), (4000, m_hard('ноут')),
    # internet / social
    (7000, m_hard('кринж', pl=False)), (5000, adj('кринжов')), (5000, ['кринжово']), (5000, m_hard('рофл')), (4000, v_it('рофл', 'рофлю')),
    (5000, ['имба', 'имбы', 'имбу', 'имбой']), (4000, m_hard('краш')), (4000, m_hard('скуф')), (4000, m_hard('абьюз', pl=False)),
    (4000, m_hard('абьюзер')), (4000, m_hard('буллинг', pl=False)), (5000, m_hard('хайп', pl=False)), (4000, v_it('хайп', 'хайплю')),
    (6000, m_hard('стрим')), (5000, m_hard('стример')), (4000, v_it('стрим', 'стримлю')), (5000, m_hard('донат')), (4000, v_it('донат', 'доначу')),
    (6000, m_hard('мем')), (4000, adj('мемн')), (5000, m_hard('зумер')), (5000, m_hard('бумер')), (4000, m_hard('скам', pl=False)),
    (4000, m_hard('скамер')), (4000, m_hard('лайфхак')), (6000, m_hard('контент', pl=False)), (5000, m_hard('блогер')),
    (4000, f_a('блогерш', 'блогерш')), (6000, m_hard('тикток', pl=False)), (4000, m_hard('тиктокер')), (7000, m_hard('телеграм', pl=False)),
    (6000, f_a('телег', 'телег')), (7000, m_hard('ютуб', pl=False)), (4000, m_hard('ютубер')), (5000, m_hard('маркетплейс')),
    (5000, m_hard('озон', pl=False)), (5000, ['вайлдберриз']), (6000, ['госуслуги', 'госуслугах', 'госуслугам', 'госуслугами', 'госуслуг']),
    (5000, m_hard('сбер', pl=False)), (4000, ['тинькофф', 'т-банк', 'сбп']), (5000, m_hard('кешбэк', pl=False)), (4000, m_hard('кэшбэк', pl=False)),
    (6000, ['селфи', 'сторис', 'рилс', 'рилсы', 'шортс']), (5000, m_hard('подкаст')), (4000, m_hard('фриланс', pl=False)), (4000, m_hard('фрилансер')),
    (5000, f_a('удалёнк', 'удалёнок')), (5000, m_hard('созвон')), (5000, ['созвонимся', 'созвониться', 'созвонились', 'созвонитесь']),
    (5000, m_hard('зум', pl=False)), (6000, m_hard('дедлайн')), (5000, m_hard('фидбек', pl=False)), (4000, m_hard('фидбэк', pl=False)),
    (5000, v_perf_it('лайкн', 'лайкну', 'лайкни')), (4000, v_at('лайка')), (5000, m_hard('репост')), (4000, v_perf_it('чекн', 'чекну', 'чекни')),
    (4000, m_hard('квадробер')), (3000, f_a('квадробик', 'квадробик')),
]

EN = """vibecoding 9000
vibecoder 6000
vibecoders 4000
vibe 9000
deepseek 8000
chatgpt 9000
openai 7000
llm 6000
llms 5000
gpt 7000
copilot 6000
gemini 7000
claude 6000
grok 6000
prompt 9000
prompts 7000
prompting 5000
finetuning 4000
fine-tuning 4000
dataset 6000
datasets 5000
embeddings 4000
inference 5000
deploy 6000
deployed 5000
repo 6000
repos 4000
commit 6000
pull 8000
github 8000
kotlin 5000
android 8000
apk 5000""".split('\n')

def write():
    out = {}
    for weight, forms in LEMMAS:
        for i, f in enumerate(forms):
            c = weight if i == 0 else int(weight * 0.45)
            if f and out.get(f, 0) < c: out[f] = c
    with open(os.path.join(ROOT, 'ru_modern.tsv'), 'w', encoding='utf-8') as fh:
        for w, c in sorted(out.items(), key=lambda kv: -kv[1]): fh.write(f'{w}\t{c}\n')
    with open(os.path.join(ROOT, 'en_modern.tsv'), 'w', encoding='utf-8') as fh:
        for line in EN:
            w, c = line.split(); fh.write(f'{w}\t{c}\n')
    print('ru_modern.tsv', len(out), 'forms; en_modern.tsv', len(EN))

if __name__ == '__main__': write()
