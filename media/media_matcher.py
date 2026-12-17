# -*- coding: utf-8 -*-
"""P0-11 Media Resolver Robust Matching.

分层匹配 (严格顺序, 低层不覆盖高层):
  L0 EXACT         正式名称/目录名直接命中
  L1 ALIAS         真实语义别名 (SEMANTIC_ALIASES; ASR 错字严禁入内)
  L1b NORMALIZED   拼音归一化后相等 (同音不同字, 如 依娜/伊娜)
  L2 CONTAINS      结构化标题包含 + 元数据弱约束 (season/language/edition)
  L3 PHONETIC_FUZZY 加权拼音编辑距离 (同音/近音容错), 带 Top1/Top2 margin 歧义判定
  L4 SEMANTIC      语义兜底 (本轮仅接口, 不接模型)
  未命中: NO_MATCH / AMBIGUOUS (宁可不播, 不要播错)

配置: resolver_config.json (与本文件同目录), 修改后重启 media server 生效.
"""
import json
import os
import re

_DIR = os.path.dirname(os.path.abspath(__file__))

# ---------------- P15: 集中配置 ----------------
DEFAULT_CONFIG = {
    "phonetic_max_ratio": 0.32,        # L3 命中的距离/长度上限
    "phonetic_min_margin": 0.08,       # top1 与 top2 最小分差, 不足 → AMBIGUOUS
    "short_query_max_ratio": 0.15,     # 短查询(< min_syllables)的更严阈值
    "short_query_min_syllables": 3,
    "near_sound_cost": 0.5,            # 近音替换代价 (n/l, an/ang, z/zh ...)
    "normal_replace_cost": 1.0,
    "insert_delete_cost": 1.0,
}
CONFIG = dict(DEFAULT_CONFIG)
_CFG = os.path.join(_DIR, "resolver_config.json")
if os.path.isfile(_CFG):
    try:
        CONFIG.update(json.load(open(_CFG, encoding="utf-8")))
        print("[matcher] config:", CONFIG, flush=True)
    except Exception as e:
        print("[matcher] config load failed:", e, flush=True)

try:
    from pypinyin import lazy_pinyin
    HAS_PINYIN = True
except ImportError:
    HAS_PINYIN = False
    print("[matcher] WARNING: pypinyin missing, phonetic layer disabled", flush=True)

# ---------------- P1/P11: 标题结构化 ----------------
SEASON_RE = re.compile(r"第([一二三四五六七八九十百0-9]+)\s*季")
EDITION_RE = re.compile(r"中文版|英语版|英文版|国语版|双语版|中英双语|原声版|原声|修复版|高清版")
LANG_RE = re.compile(r"中文|英语|英文|国语|双语|日语|韩语")
YEAR_RE = re.compile(r"(19|20)\d{2}(?!\d)")
_CN_NUM = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4, "五": 5,
           "六": 6, "七": 7, "八": 8, "九": 9, "十": 10}


def cn_to_int(s):
    s = s.strip()
    if s.isdigit():
        return int(s)
    total, cur = 0, 0
    for ch in s:
        if ch == "十":
            total += (cur or 1) * 10
            cur = 0
        elif ch in _CN_NUM:
            cur = _CN_NUM[ch]
        elif ch == "百":
            total += (cur or 1) * 100
            cur = 0
    return total + cur


def parse_title(name):
    """目录名/标题 → {canonical_title, season, edition, language, year}"""
    n = name
    out = {"season": None, "edition": None, "language": None, "year": None}
    m = SEASON_RE.search(n)
    if m:
        out["season"] = cn_to_int(m.group(1))
        n = SEASON_RE.sub(" ", n)
    m = EDITION_RE.search(n)
    if m:
        out["edition"] = m.group(0)
        n = n.replace(m.group(0), " ")
    m = LANG_RE.search(n)
    if m:
        out["language"] = m.group(0)
        n = n.replace(m.group(0), " ")
    m = YEAR_RE.search(n)
    if m:
        out["year"] = m.group(0)
        n = n.replace(m.group(0), " ")
    canon = re.sub(r"[\s\-_·。.,，:：()（）\[\]【】]+", " ", n).strip()
    out["canonical_title"] = canon or name.strip()
    return out


def norm_text(s):
    return re.sub(r"[\s\-_·。.,，:：()（）\[\]【】\"'“”‘’!！?？]+", "", s or "")


# ---------------- P3: 拼音归一化 ----------------
def pinyin_seq(s):
    """汉字→无声调小写拼音音节; ü/v 统一; 儿化'儿'正规化; '艾斯'序列归一为字母 s.
    全大写拉丁缩写 (SSS/PAW) 拆为单字母; 拼音音节本身保持完整。"""
    if not HAS_PINYIN:
        return None
    out = []
    for tok in lazy_pinyin(norm_text(s)):
        if tok.isupper():                         # 非拼音的拉丁缩写: 逐字母
            out.extend(list(tok.lower()))
            continue
        t = tok.lower().replace("v", "u")
        if t == "er" and out:                     # 儿化后缀不计
            continue
        out.append(t)
    # '艾斯'(ai si) → 字母 s (字母 S 的中文读法); 逐对折叠
    collapsed, i = [], 0
    while i < len(out):
        if i + 1 < len(out) and out[i] == "ai" and out[i + 1] == "si":
            collapsed.append("s")
            i += 2
        else:
            collapsed.append(out[i])
            i += 1
    return collapsed


# ---------------- P4: 加权编辑距离 ----------------
_CLOSE_INITIAL = ({"n", "l"}, {"s", "sh"}, {"z", "zh"}, {"c", "ch"}, {"f", "h"})
_CLOSE_FINAL = (("an", "ang"), ("in", "ing"), ("en", "eng"), ("uan", "uang"), ("ian", "iang"))


def syl_cost(a, b):
    if a == b:
        return 0.0
    near = CONFIG["near_sound_cost"]
    ia, ib = (a[:1] if a else ""), (b[:1] if b else "")
    fa, fb = a[len(ia):], b[len(ib):]
    if ia and ib:
        prefix_rel = (not fa) or (not fb) or fa == fb \
            or fa.startswith(fb) or fb.startswith(fa) \
            or any({fa, fb} == set(p) for p in _CLOSE_FINAL)
        if ia == ib and prefix_rel:
            return near                            # 同声母+韵母近音 (yin/yi, qia/qiang)
        if any({ia, ib} == set(p) for p in _CLOSE_INITIAL) and fa == fb:
            return near                            # 声母混淆 (n/l, s/sh ...)
    if a and b and (a in b or b in a):
        return near + 0.25                         # 包含关系 (nian/na)
    return CONFIG["normal_replace_cost"]


def seq_distance(a, b):
    la, lb = len(a), len(b)
    ic = CONFIG["insert_delete_cost"]
    prev = [j * ic for j in range(lb + 1)]
    for i in range(1, la + 1):
        cur = [i * ic] + [0.0] * lb
        for j in range(1, lb + 1):
            cur[j] = min(prev[j] + ic, cur[j - 1] + ic,
                         prev[j - 1] + syl_cost(a[i - 1], b[j - 1]))
        prev = cur
    return prev[lb]


# ---------------- P10: 语义别名 (真实叫法; ASR 错字禁止入内) ----------------
SEMANTIC_ALIASES = {
    "SSS视频": ["英语儿歌", "英文儿歌", "英语歌", "英文歌", "Super Simple Songs", "SSS", "鹅妈妈"],
    "SSS音频": ["英语儿歌音频", "英文儿歌音频", "英文歌音频"],
}


def _slug(name, seq):
    base = re.sub(r"[^a-z0-9]+", "_", "-".join(seq or []))[:40].strip("_")
    if not base:
        base = "m%x" % (abs(hash(name)) % 0xFFFF)
    return base


def make_entry(folder, items, ctype, parent=""):
    meta = parse_title(folder)
    pseq = pinyin_seq(meta["canonical_title"])
    category = CATEGORY_BY_PARENT.get(parent) or _guess_category(folder, ctype)
    entry = {
        "id": _slug(folder, pseq) or _slug(folder, [folder]),
        "folder_name": folder,
        "display_title": folder,
        "canonical_title": meta["canonical_title"],
        "season": meta["season"],
        "edition": meta["edition"],
        "language": meta["language"],
        "year": meta["year"],
        "aliases": SEMANTIC_ALIASES.get(folder, []),
        "category": category,
        "type": ctype,
        "episode_count": len(items),
        "items": items,
    }
    return entry


CATEGORY_BY_PARENT = {"动画": "animation", "儿歌": "songs", "故事": "story",
                      "绘本": "book", "音频": "audio"}


def _guess_category(folder, ctype):
    if ctype == "book":
        return "book"
    for k, v in (("儿歌", "songs"), ("音频", "audio"), ("歌", "songs")):
        if k in folder:
            return v
    return "animation" if ctype == "series" else "media"


def build_catalog(series=None, singles=None, books=None, root=None):
    """media_server 的 SERIES/SINGLES/BOOKS → 结构化 catalog (P11)"""
    catalog = []
    if series:
        for folder, items in series.items():
            parent = ""
            if root:
                try:
                    parent = os.path.basename(os.path.dirname(os.path.join(root, folder)))
                except Exception:
                    parent = ""
            base, marker, suffix = folder.rpartition(" · 版本")
            if marker and re.fullmatch("[a-f0-9]{12}", suffix) and base in series:
                entry = make_entry(base, items, "series", parent)
                parts = items[0]["path"].split("/")[:-1]
                primary = series[base][0]["path"].split("/")[:-1]
                source = next((part for i, part in enumerate(parts)
                               if i >= len(primary) or part != primary[i]), suffix[:6])
                entry.update(folder_name=folder, display_title=folder,
                             id="variant_" + suffix, edition=source + " · " + str(len(items)) + "集")
            else:
                entry = make_entry(folder, items, "series", parent)
            catalog.append(entry)
    if singles:
        for s in singles:
            e = make_entry(s["title"], [{"index": 1, "title": s["title"], "path": s["path"]}], "file")
            e["canonical_title"] = parse_title(s["title"])["canonical_title"]
            catalog.append(e)
    if books:
        for name, pages in books.items():
            e = make_entry(name, pages, "book")
            e["category"] = "book"
            catalog.append(e)
    return catalog


def write_catalog_json(catalog, path):
    slim = [{k: e[k] for k in ("id", "canonical_title", "display_title", "folder_name",
                               "aliases", "category", "season", "language", "edition",
                               "episode_count")} for e in catalog]
    try:
        json.dump(slim, open(path, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    except OSError as e:
        print("[matcher] catalog write failed:", e, flush=True)


# ---------------- P2: 查询结构化 (第三季汪汪队 → season=3, title=汪汪队) ----------------
_LEAD_RE = re.compile(r"^(?:我要看|给我放|帮我放|放一下|播放|来点|来一首|看|放|唱)(?:一集|一个|一部|点|些)?")
_TAIL_RE = re.compile(r"(?:的)?(?:视频|动画|动画片|儿歌|歌曲|一集)$")


def parse_query(q):
    s = (q or "").strip()
    m = SEASON_RE.search(s)
    season = cn_to_int(m.group(1)) if m else None
    if m:
        s = SEASON_RE.sub(" ", s)
    s = _LEAD_RE.sub(" ", s)
    s = _TAIL_RE.sub(" ", s).strip()
    return {"raw": q, "season": season, "title": s.strip() or (q or "").strip()}


# ---------------- 匹配主流程 ----------------
def _score_entry(qp, entry):
    """查询拼音 vs canonical+aliases; 前缀对齐与全对齐取小 (P2: 非唯一启发式)"""
    best = None
    for text in [entry["canonical_title"]] + list(entry.get("aliases", [])):
        t = pinyin_seq(text)
        if not t:
            continue
        seg = t[:len(qp)] if len(t) >= len(qp) else t
        d = seq_distance(qp, seg) / max(1, len(qp))
        if len(t) > 2:
            d = min(d, seq_distance(qp, t) / max(len(qp), len(t)))
        best = d if best is None else min(best, d)
    return best if best is not None else 9.9


def _log_resolve(payload):
    print("[MEDIA_RESOLVE] " + json.dumps(payload, ensure_ascii=False), flush=True)


def resolve(query, catalog):
    """匹配主入口. 返回:
    {stage, result: MATCH|AMBIGUOUS|NO_MATCH, entry, candidates, top1, top2, margin,
     query:{raw,title,season,season_in_query}, reason}"""
    qn = norm_text(query)
    pq = parse_query(query)
    qp = pinyin_seq(pq["title"])
    rec = {"query_raw": query, "query_norm": qn,
           "query_pinyin": " ".join(qp or []), "query_season": pq["season"]}
    log = lambda **kw: _log_resolve({**rec, **kw})

    if not catalog:
        log(stage="NO_INPUT", result="NO_MATCH", reason="empty catalog")
        return {"stage": "NO_MATCH", "result": "NO_MATCH", "entry": None,
                "candidates": [], "top1": None, "top2": None, "margin": None,
                "query": pq, "reason": "empty catalog"}

    # Explicit folder selections take priority over ambiguous normalized family names.
    for e in catalog:
        if query == e["folder_name"]:
            return _hit(e, "EXACT", qn, pq)
    # Additional copies must not compete with their primary in fuzzy searches.
    catalog = [e for e in catalog if not e["id"].startswith("variant_")]
    # L0 EXACT: 目录名/正式名
    for e in catalog:
        if qn in (norm_text(e["folder_name"]), norm_text(e["canonical_title"])):
            log(stage="EXACT", result="MATCH", media_id=e["id"], top1=e["display_title"])
            return _hit(e, "EXACT", qn, pq)

    # L1 ALIAS: 语义别名
    for e in catalog:
        for al in e.get("aliases", []):
            if qn == norm_text(al):
                log(stage="ALIAS", result="MATCH", media_id=e["id"], top1=e["display_title"],
                    matched_alias=al, alias_kind="SEMANTIC_ALIAS")
                return _hit(e, "ALIAS", qn, pq)

    # L1b NORMALIZED: 拼音相同 (同音不同字); 多个不同资源同音 → AMBIGUOUS
    if qp:
        norm_hits = []
        for e in catalog:
            if qp == pinyin_seq(e["canonical_title"]):
                norm_hits.append(e)
                continue
            for al in e.get("aliases", []):
                if qp == pinyin_seq(al):
                    norm_hits.append(e)
                    break
        if norm_hits:
            # 查询带季数 → 先按季收窄再判歧义 ("汪汪队立大功第三季" ≠ 多季全歧义)
            if len(norm_hits) > 1 and pq["season"] is not None:
                narrowed = [e for e in norm_hits if e["season"] == pq["season"]]
                if narrowed:
                    norm_hits = narrowed
            folders = {e["folder_name"] for e in norm_hits}
            if len(folders) > 1:
                if pq["season"] is not None:
                    # 明确说了季但仍多候选 → 真歧义
                    log(stage="NORMALIZED", result="AMBIGUOUS", reason="AMBIGUOUS_NO_AUTO_PLAY",
                        candidates=sorted(folders))
                    return {"stage": "NORMALIZED", "result": "AMBIGUOUS", "entry": None,
                            "candidates": sorted(folders), "top1": None, "top2": None,
                            "margin": None, "query": pq, "reason": "AMBIGUOUS_NO_AUTO_PLAY"}
                # 裸标题多目录同音 → 不在此判歧义, 交给 L3 margin
            else:
                e = norm_hits[0]
                log(stage="NORMALIZED", result="MATCH", media_id=e["id"], top1=e["display_title"])
                return _hit(e, "NORMALIZED", qn, pq)

    # L2 CONTAINS / 结构化: 元数据弱约束 (season), 标题包含
    tq = norm_text(pq["title"])
    contains = []
    for e in catalog:
        if pq["season"] is not None and e["season"] is not None and pq["season"] != e["season"]:
            continue
        cn = norm_text(e["canonical_title"])
        if tq and (tq in cn or cn in tq):
            contains.append(e)
    if contains:
        fams = {e["canonical_title"] for e in contains}
        if len(fams) == 1:
            e = _pick_in_family(contains, pq)
            log(stage="CONTAINS", result="MATCH", media_id=e["id"], top1=e["display_title"],
                season_in_query=pq["season"])
            return _hit(e, "CONTAINS", qn, pq)

    # L3 PHONETIC_FUZZY: 全库打分, Top1/Top2 + margin (Top2 按不同 canonical 族取, 同族多季不算歧义)
    if qp:
        scored = []
        for e in catalog:
            s = _score_entry(qp, e)
            scored.append((s, e))
        scored.sort(key=lambda x: x[0])
        top1_s, top1_e = scored[0]
        top2_s, top2_e = None, None
        for s, e in scored[1:]:
            if e["canonical_title"] != top1_e["canonical_title"]:
                top2_s, top2_e = s, e
                break
        short = len(qp) < CONFIG["short_query_min_syllables"]
        thr = CONFIG["short_query_max_ratio"] if short else CONFIG["phonetic_max_ratio"]
        margin = (round(top2_s - top1_s, 3) if top2_s is not None else None)

        if top1_s > thr:
            log(stage="PHONETIC_FUZZY", result="NO_MATCH", top1=top1_e["display_title"],
                top1_score=round(top1_s, 3), top2=(top2_e["display_title"] if top2_e else None),
                top2_score=(round(top2_s, 3) if top2_s is not None else None), margin=margin,
                threshold=thr, reason="best above threshold")
            return _none("NO_MATCH", "PHONETIC_FUZZY", rec, scored, top1_s, top2_s, pq)

        if top2_s is not None and top1_s <= thr:
            if margin is not None and margin < CONFIG["phonetic_min_margin"]:
                log(stage="PHONETIC_FUZZY", result="AMBIGUOUS", top1=top1_e["display_title"],
                    top1_score=round(top1_s, 3), top2=top2_e["display_title"],
                    top2_score=round(top2_s, 3), margin=margin,
                    reason="AMBIGUOUS_NO_AUTO_PLAY")
                return {"stage": "PHONETIC_FUZZY", "result": "AMBIGUOUS", "entry": None,
                        "candidates": [top1_e["display_title"], top2_e["display_title"]],
                        "top1": top1_e["display_title"], "top2": top2_e["display_title"],
                        "margin": margin, "query": pq, "reason": "AMBIGUOUS_NO_AUTO_PLAY"}
        if short:
            log(stage="PHONETIC_FUZZY", result="NO_MATCH", reason="short query below strict threshold",
                top1_score=round(top1_s, 3))
            return _none("NO_MATCH", "PHONETIC_FUZZY", rec, scored, top1_s, top2_s, pq)

        e = _pick_in_family([x for s, x in scored if s <= thr + 1e-9], pq)
        log(stage="PHONETIC_FUZZY", result="MATCH", media_id=e["id"], top1=e["display_title"],
            top1_score=round(top1_s, 3), top2=(top2_e["display_title"] if top2_e else None),
            top2_score=(round(top2_s, 3) if top2_s is not None else None), margin=margin)
        return _hit(e, "PHONETIC_FUZZY", qn, pq)

    log(stage="NO_MATCH", result="NO_MATCH", reason="empty query title")
    return _none("NO_MATCH", "NO_MATCH", rec, [], None, None, pq)


def _pick_in_family(entries, pq):
    """同族 (同 canonical) 多季/多版本选择: season 精确 > 版本词 > 最低季 > 第一个"""
    raw = pq.get("raw") or ""
    if pq["season"] is not None:
        exact = [e for e in entries if e["season"] == pq["season"]]
        if exact:
            return exact[0]
    for word in ("原声", "英文版", "英语版", "中文版", "国语版"):
        if word in raw:
            pref = [e for e in entries if word in (e.get("edition") or "") or word in e["folder_name"]]
            if pref:
                return sorted(pref, key=lambda e: e["season"] or 0)[0]
    no_season = [e for e in entries if e["season"] is None]
    pool = no_season or sorted([e for e in entries if e["season"] is not None],
                               key=lambda e: e["season"] or 0)
    return pool[0] if pool else entries[0]


def _hit(entry, stage, qn, pq):
    return {"stage": stage, "result": "MATCH", "entry": entry,
            "candidates": [entry["display_title"]], "top1": entry["display_title"],
            "top2": None, "margin": None, "query": pq, "reason": stage}


def _none(result, stage, rec, scored, top1_s, top2_s, pq):
    return {"stage": stage, "result": result, "entry": None,
            "candidates": [], "top1": None, "top2": None, "margin": None,
            "query": pq, "reason": result}


# ---------------- P8: 语义兜底接口 (本轮不接模型) ----------------
class SemanticMediaResolver:
    """L4 语义兜底. 当 L3 = NO_MATCH/AMBIGUOUS 时可调用.

    输入: query + 候选(≤20): [{id, title, aliases, category, season, edition}]
    输出: {"media_id": ..., "confidence": 0..1, "reason": str}; confidence 低不得自动播放.
    接入方式(任选): brain /intent(GLM) 附带候选列表 / 本地 Ollama / embedding.
    本轮只定义契约, resolve 恒返回 None (上层直接 NO_MATCH/AMBIGUOUS).
    """

    def resolve(self, query, candidates):
        return None
