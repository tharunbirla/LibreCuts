#!/usr/bin/env python3
"""Make Sarabun's Thai layout rules apply when text is shaped as Latin.

FFmpeg 8.0 drawtext always shapes with HB_SCRIPT_LATIN (fixed in FFmpeg 9 by
commit 1f9888beb0), so lookups registered only for 'thai' are skipped and tone
marks collide with vowels. This registers the same features for 'latn'/'DFLT'.

Usage: pip install fonttools && python patch_thai_font.py in.ttf out.ttf
"""
import sys
from fontTools.ttLib import TTFont

font = TTFont(sys.argv[1], recalcTimestamp=False)
for tag in ("GSUB", "GPOS"):
    table = font[tag].table
    scripts = {r.ScriptTag: r.Script for r in table.ScriptList.ScriptRecord}
    records = table.FeatureList.FeatureRecord
    thai = scripts["thai"].DefaultLangSys.FeatureIndex
    for name in ("DFLT", "latn"):
        if name not in scripts:
            continue
        langsys = [scripts[name].DefaultLangSys] + [r.LangSys for r in scripts[name].LangSysRecord]
        for ls in filter(None, langsys):
            # HarfBuzz only uses one feature per tag, so merge lookups into it.
            own = {records[i].FeatureTag: i for i in ls.FeatureIndex}
            for i in thai:
                tag_ = records[i].FeatureTag
                if tag_ not in own:
                    own[tag_] = i
                    ls.FeatureIndex.append(i)
                elif own[tag_] != i:
                    feature = records[own[tag_]].Feature
                    merged = set(feature.LookupListIndex) | set(records[i].Feature.LookupListIndex)
                    feature.LookupListIndex = sorted(merged)
                    feature.LookupCount = len(merged)
            ls.FeatureIndex.sort()
            ls.FeatureCount = len(ls.FeatureIndex)
font.save(sys.argv[2])
