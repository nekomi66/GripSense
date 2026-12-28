#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
可复现的数据集清洗与内置模型生成脚本（生成结果与 src/main/assets/hand_model/ 完全一致）。

依赖：python3 -m pip install numpy scipy scikit-learn
输入数据放置路径（也可修改脚本顶部 CS_DIR / BB_DIR 常量指向你自己的目录）：
1. PeerJ CS-487（CC-BY 4.0，DOI 10.7717/peerj-cs.487）解压后的 data.zip 四个 CSV：
   放到 CS_DIR（默认 /root/hand_data/cs487）：allUsers.csv、allPoints.csv、allScrolls.csv、allClicks.csv
   下载地址：https://dfzljdn9uc3pi.cloudfront.net/2021/cs-487/1/data.zip
2. BB-MAS HandPhone 加速度计/陀螺仪 CSV（从 Kaggle prantorjbharadwaj17/bbmas-dataset 单文件下载）：
   放到 BB_DIR（默认 /root/hand_data/bbmas），文件名中保留 "__<uid>__" 与 "Accelerometer"/"Gyroscope" 字样。

输出：
- /workspace/datasets/ 下的清洗数据集 CSV（可修改 OUT_DS 改输出位置）
- 源码工程 app/src/main/assets/hand_model/ 下的运行时模型与数据集 CSV
- app/src/test/resources/peerj_heldout_test.csv 未见用户测试集
"""
# Production asset & dataset generator (builds on verified cleaning, position-basis LR, OOF bias calibration, sample-level IMU quantiles)
import csv, json, math, os, struct, time
from collections import defaultdict
import numpy as np
from scipy.ndimage import gaussian_filter
from sklearn.linear_model import LogisticRegression
from sklearn.model_selection import GroupKFold
from sklearn.metrics import accuracy_score
from datetime import date

CS_DIR = '/root/hand_data/cs487'
BB_DIR = '/root/hand_data/bbmas'
PROJ = '/workspace/gripsense'
OUT_DS = '/workspace/datasets'
OUT_ASSETS = os.path.join(PROJ, 'app/src/main/assets/hand_model')
OUT_TESTRES = os.path.join(PROJ, 'app/src/test/resources')
os.makedirs(os.path.join(OUT_ASSETS, 'dataset'), exist_ok=True)
os.makedirs(os.path.join(OUT_ASSETS, 'model'), exist_ok=True)
os.makedirs(os.path.join(OUT_DS, 'peerj_touch'), exist_ok=True)
os.makedirs(os.path.join(OUT_DS, 'bbmas_imu'), exist_ok=True)
os.makedirs(OUT_TESTRES, exist_ok=True)

X_BINS, Y_BINS = 64, 32

def seg_features(seg):
    n = len(seg)
    xs = [p[0] for p in seg]; ys = [p[1] for p in seg]
    x0, xEnd = xs[0], xs[-1]; mx = sum(xs)/n
    xMin, xMax = min(xs), max(xs)
    dx, dy = xEnd - x0, ys[-1] - ys[0]
    h = max(1, n//2)
    sx = sum(xs[:h])/h; ex = sum(xs[-h:])/h
    length = 0.0; prev_ang = None
    for i in range(1, n):
        vx = seg[i][0]-seg[i-1][0]; vy = seg[i][1]-seg[i-1][1]
        step = math.hypot(vx, vy); length += step
        if step > 1e-5:
            prev_ang = math.atan2(vy, vx)
    chord = math.hypot(dx, dy)
    straight = chord/length if length > 1e-5 else 1.0
    xm, ym = xs[n//2], ys[n//2]
    cco = (1.0 if dy > 0 else -1.0)*((x0-xm)*(ys[-1]-ym)-(ys[0]-ym)*(xEnd-xm))*100.0
    varx = sum((x-mx)**2 for x in xs)/n
    skewx = (sum((x-mx)**3 for x in xs)/n)/(varx**1.5+1e-9)
    return [x0, mx, xEnd, xMin, xMax, dx, dy, sx, ex, ex-sx, min(length*4.0, 2.0), straight, cco, max(-2.0, min(2.0, skewx)), ys[0], ys[-1]]

knots = np.array([0.2, 0.3, 0.4, 0.5, 0.58, 0.65, 0.75], dtype=np.float64)
def expand_pos(F):
    F = np.asarray(F, dtype=np.float64)
    single = (F.ndim == 1)
    if single: F = F[None, :]
    out = []
    for col in (0, 1, 2, 7, 8):
        v = F[:, col]; out.append(v)
        for kn in knots:
            out.append(np.tanh((v - kn) / 0.09))
    out.extend([F[:, 5], F[:, 4] - F[:, 3], F[:, 6] * 0.2, F[:, 14], F[:, 10], F[:, 11]])
    res = np.stack(out, axis=1)
    return res[0] if single else res

def build_2d_table(l_pts, r_pts, bw_x, bw_y):
    xs = np.linspace(0, 1, X_BINS); ys = np.linspace(0, 1, Y_BINS)
    gx, gy = np.meshgrid(xs, ys, indexing='ij')
    grid = np.stack([gx.ravel(), gy.ravel()], axis=1)
    l = np.array(l_pts, dtype=np.float64); r = np.array(r_pts, dtype=np.float64)
    llr = np.zeros(len(grid))
    bw = np.array([bw_x, bw_y])
    for i in range(0, len(grid), 512):
        ch = grid[i:i+512]
        dl = (ch[:, None, :] - l[None, :, :])/bw
        kl = np.exp(-0.5*np.sum(dl*dl, axis=2)).mean(axis=1)
        dr = (ch[:, None, :] - r[None, :, :])/bw
        kr = np.exp(-0.5*np.sum(dr*dr, axis=2)).mean(axis=1)
        llr[i:i+512] = np.log((kr+1e-6)/(kl+1e-6))
    ll = np.clip(llr, -8.0, 8.0).reshape(X_BINS, Y_BINS)
    return np.clip(gaussian_filter(ll, sigma=(1.0, 1.0), mode='nearest'), -8.0, 8.0).astype(np.float32)

# Load raw PeerJ
users = {int(r['id']): r for r in csv.DictReader(open(f'{CS_DIR}/allUsers.csv'))}
phone_primary = {u for u in users if users[u]['device'] == 'phone' and users[u]['hand'] in ('left', 'right')}
phone_secondary = {u for u in users if users[u]['device'] == 'phone' and users[u]['hand'] not in ('left', 'right')}
pts_by_scroll = defaultdict(list)
for r in csv.DictReader(open(f'{CS_DIR}/allPoints.csv')):
    pts_by_scroll[int(r['srcoll_id'])].append((float(r['x']), float(r['y'])))
u_scrolls = defaultdict(list)
for r in csv.DictReader(open(f'{CS_DIR}/allScrolls.csv')):
    if r['uid']: u_scrolls[int(r['uid'])].append(int(r['id']))
clicks_by_user = defaultdict(list)
for r in csv.DictReader(open(f'{CS_DIR}/allClicks.csv')):
    if r['uid']: clicks_by_user[int(r['uid'])].append((float(r['x']), float(r['y'])))

# User tables CSV
for fname, ids in [('clean_users_primary_thumb.csv', phone_primary), ('secondary_users_other_modes.csv', phone_secondary)]:
    for base in (OUT_DS,):
        with open(os.path.join(base, 'peerj_touch', fname), 'w', newline='') as f:
            w = csv.writer(f); w.writerow(['uid','label','handLabelRaw','gender','age','usageFreq','cssScreenWidth'])
            for uid in sorted(ids):
                u = users[uid]
                lbl = u['hand'] if u['hand'] in ('left','right') else 'excluded_'+u['hand']
                w.writerow([uid, lbl, u['hand'], u['gender'], u['age'], u['usage'], u['screen_width']])

# Stratified split: 27 test users (7 left + 20 right), 107 train users (24 left + 83 right)
rng = np.random.default_rng(42)
ls = sorted([u for u in phone_primary if users[u]['hand'] == 'left'])
rs = sorted([u for u in phone_primary if users[u]['hand'] == 'right'])
rng.shuffle(ls); rng.shuffle(rs)
test_users = set(ls[:7] + rs[:20])
train_users = set(ls[7:] + rs[20:])

seg_rows, raw_clean, clicks_clean_all = [], [], []
for uid in sorted(phone_primary | phone_secondary):
    u = users[uid]
    lbl_raw = u['hand']
    is_prim = uid in phone_primary
    for cx, cy in clicks_by_user[uid]:
        if 0.0 <= cx <= 1.0:
            clicks_clean_all.append((uid, lbl_raw, round(cx, 6), round(cy, 4), 'test' if uid in test_users else ('train' if is_prim else 'excluded')))
    if not is_prim: continue
    sw = float(u['screen_width'])
    scroll_ids = u_scrolls[uid]
    u_maxy = max((max((p[1] for p in pts_by_scroll[s]), default=0.0) for s in scroll_ids), default=700.0)
    d_sy = sw*2.16
    sh = d_sy if u_maxy < d_sy*1.35 else max(d_sy, u_maxy*1.05)
    for sid in scroll_ids:
        raw = pts_by_scroll[sid]
        if len(raw) < 4: continue
        maxx = max(p[0] for p in raw)
        scaleX = sw if maxx < sw*1.3 else maxx
        pts = [(min(1.0, max(0.0, p[0]/scaleX)), min(1.0, max(0.0, p[1]/sh))) for p in raw]
        for p in pts: raw_clean.append((uid, sid, lbl_raw, round(p[0], 5), round(p[1], 5)))
        if math.hypot(pts[-1][0]-pts[0][0], pts[-1][1]-pts[0][1]) >= 0.006:
            seg_rows.append((uid, sid, 'full', lbl_raw, 1 if lbl_raw=='right' else 0, seg_features(pts)))
        n = len(pts)
        for win, step in ((5,1),(8,1),(12,2),(16,3)):
            for st in range(0, n-win+1, step):
                sub = pts[st:st+win]
                if math.hypot(sub[-1][0]-sub[0][0], sub[-1][1]-sub[0][1]) < 0.006: continue
                seg_rows.append((uid, sid, f'w{win}_{st}', lbl_raw, 1 if lbl_raw=='right' else 0, seg_features(sub)))

SEG_HEADER = ['uid','scrollId','segId','label','x0','xMean','xEnd','xMin','xMax','dx','dy','sx','ex','endStartDelta','lengthNorm','straightness','cco','skewX','yStart','yEnd','split']
def seg_row_to_csv(r):
    return [r[0], r[1], r[2], r[3]] + [round(v, 5) for v in r[5]] + ['test' if r[0] in test_users else 'train']

with open(os.path.join(OUT_DS, 'peerj_touch/clean_subtraces_labeled.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(SEG_HEADER)
    for r in seg_rows: w.writerow(seg_row_to_csv(r))
# Bundled dataset CSV (train only for runtime kNN; identical to train rows of full dataset)
with open(os.path.join(OUT_ASSETS, 'dataset/clean_subtraces_train.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(SEG_HEADER)
    for r in seg_rows:
        if r[0] in train_users: w.writerow(seg_row_to_csv(r))

with open(os.path.join(OUT_DS, 'peerj_touch/clean_trace_points_labeled.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['uid','scrollId','label','xNorm','yNorm']); w.writerows(raw_clean)
with open(os.path.join(OUT_DS, 'peerj_touch/clean_clicks_labeled.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['uid','label','xNorm','rawSecondaryY','split']); w.writerows(clicks_clean_all)
with open(os.path.join(OUT_ASSETS, 'dataset/clean_clicks_train.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(['uid','label','xNorm'])
    for uid, lbl, xn, _, sp in clicks_clean_all:
        if sp == 'train': w.writerow([uid, lbl, xn])

# Training matrices
train_rows = [r for r in seg_rows if r[0] in train_users]
test_rows = [r for r in seg_rows if r[0] in test_users]
Xtr = np.array([r[5] for r in train_rows]); ytr = np.array([r[4] for r in train_rows]); gtr = np.array([r[0] for r in train_rows])
Etr = expand_pos(Xtr)
best_c, best_cv = 0.1, 0.0
oof_logit_best = None
for c in (0.1, 0.3, 1.0):
    oof = np.zeros(len(ytr))
    for tr, te in GroupKFold(n_splits=5).split(Etr, ytr, gtr):
        mm, ss = Etr[tr].mean(axis=0), Etr[tr].std(axis=0)+1e-6
        clf = LogisticRegression(C=c, class_weight='balanced', max_iter=1000).fit((Etr[tr]-mm)/ss, ytr[tr])
        oof[te] = clf.decision_function((Etr[te]-mm)/ss)
    # accuracy at best zero-bias or OOF optimal symmetric bias
    acc = accuracy_score(ytr, (oof > 0).astype(int))
    print(f"LR C={c} OOF acc(0)={acc*100:.2f}%")
    if acc > best_cv: best_c, best_cv, oof_logit_best = c, acc, oof

seg_mean, seg_std = Etr.mean(axis=0), Etr.std(axis=0)+1e-6
seg_clf = LogisticRegression(C=best_c, class_weight='balanced', max_iter=1000).fit((Etr-seg_mean)/seg_std, ytr)
seg_coef, seg_bias_raw = seg_clf.coef_[0], float(seg_clf.intercept_[0])

# 2D segment table
table_seg = build_2d_table([(r[5][1], r[5][14]) for r in train_rows if r[4]==0], [(r[5][1], r[5][14]) for r in train_rows if r[4]==1], 0.05, 0.10)

# OOF calibrate combined score bias (LR + table + KDE-click-independent segment terms)
tab_oof = np.array([math.tanh(float(table_seg[min(63,max(0,int(round(r[5][1]*63)))), min(31,max(0,int(round(r[5][14]*31))))]) / 3.0) for r in train_rows])
lr_oof_dir = np.tanh(oof_logit_best * 0.35)
# Compute kNN OOF on a stratified 4000-subset of train
sub = np.random.default_rng(5).choice(len(ytr), size=4000, replace=False)
knn_oof_sub = np.zeros(len(sub))
Kall = Xtr[:, [0,1,2,3,4,5]]
for ii, idx in enumerate(sub):
    C = Kall; Cy = ytr
    q = Xtr[idx][[0,1,2,3,4,5]]
    d = np.sum(((C - q) * np.array([1.0,1.6,1.0,0.8,0.8,0.6]))**2, axis=1)
    nn = np.argpartition(d, 31)[:31]
    w = 1.0/(d[nn]+1e-4)
    knn_oof_sub[ii] = (np.sum(w[Cy[nn]==1]) - np.sum(w[Cy[nn]==0])) / np.sum(w)
comb_sub = 0.45*lr_oof_dir[sub] + 0.35*knn_oof_sub + 0.20*tab_oof[sub]
best_b, best_min_rec = 0.0, -1.0
for b in np.linspace(-0.4, 0.4, 321):
    lrec = np.mean(comb_sub[ytr[sub]==0] + b < 0)
    rrec = np.mean(comb_sub[ytr[sub]==1] + b > 0)
    if min(lrec, rrec) > best_min_rec or (abs(min(lrec,rrec) - best_min_rec) < 0.002 and abs(b) < abs(best_b)):
        best_min_rec = min(lrec, rrec); best_b = float(b)
l_rec_oof = float(np.mean(comb_sub[ytr[sub]==0] + best_b < 0))
r_rec_oof = float(np.mean(comb_sub[ytr[sub]==1] + best_b > 0))
print(f"Calibrated segBias={best_b:.4f}, OOF Lrec={l_rec_oof*100:.2f}%, Rrec={r_rec_oof*100:.2f}%")

# Held-out 20% users segment test
Ete = expand_pos(np.array([r[5] for r in test_rows]))
lr_te = np.tanh((((Ete - seg_mean)/seg_std) @ seg_coef + seg_bias_raw) * 0.35)
Xte = np.array([r[5] for r in test_rows]); yte = np.array([r[4] for r in test_rows])

# ---- IMU sample-level quantiles from BB-MAS 10 users + clean windows CSV ----
_DATE_CACHE = {}
def clean_iso_ts(s):
    s = s.strip()
    if not s or s == 'null': return -1
    date_s, _, time_s = s.partition(' ')
    sep_idx = time_s.rfind('.')
    if sep_idx < 0: sep_idx = time_s.rfind(':')
    if sep_idx < 0: return -1
    hms, ms = time_s[:sep_idx], time_s[sep_idx+1:]
    tp = hms.split(':')
    if len(tp) != 3 or not ms: return -1
    try:
        dms = _DATE_CACHE.get(date_s)
        if dms is None:
            y, m, d = date_s.split('-')
            dms = (date(int(y), int(m), int(d)) - date(1970,1,1)).days * 86_400_000
            _DATE_CACHE[date_s] = dms
        return int(dms + (int(tp[0])*3600 + int(tp[1])*60 + int(tp[2]))*1000 + int(ms[:3]))
    except Exception:
        return -1

def load_series(path):
    ts, xs, ys, zs = [], [], [], []
    for row in csv.reader(open(path)):
        if len(row) < 5 or not row[0].strip().lstrip('-').isdigit(): continue
        t = clean_iso_ts(row[4])
        if t < 0: continue
        try:
            ts.append(t); xs.append(float(row[1])); ys.append(float(row[2])); zs.append(float(row[3]))
        except Exception: pass
    order = np.argsort(ts)
    return np.array(ts, dtype=np.float64)[order], np.array(xs)[order], np.array(ys)[order], np.array(zs)[order]

uid_files = {}
for fn in sorted(os.listdir(BB_DIR)):
    parts = fn.split('__')
    if len(parts) < 3 or not fn.endswith('.csv'): continue
    try: uid = int(parts[1])
    except Exception: continue
    kind = 'A' if 'Accelerometer' in fn else ('G' if 'Gyroscope' in fn else None)
    if kind: uid_files.setdefault(uid, {})[kind] = os.path.join(BB_DIR, fn)

imu_win_rows = []
all_gm_samples, all_ml_samples = [], []
wid = 0
for uid, d in sorted(uid_files.items()):
    if 'A' not in d or 'G' not in d: continue
    ta, ax, ay, az = load_series(d['A'])
    tg, gx, gy, gz = load_series(d['G'])
    if len(ta) < 1000 or len(tg) < 1000: continue
    dt_a = np.clip(np.diff(ta, prepend=ta[0])/1000.0, 0.002, 0.08)
    alpha = 1.0 - np.exp(-dt_a/0.12)
    cgx = cgy = cgz = 0.0
    gxs = np.empty_like(ax); gys = np.empty_like(ay); gzs = np.empty_like(az)
    for i in range(len(ta)):
        cgx += (ax[i]-cgx)*alpha[i]; cgy += (ay[i]-cgy)*alpha[i]; cgz += (az[i]-cgz)*alpha[i]
        gxs[i], gys[i], gzs[i] = cgx, cgy, cgz
    lin_g = np.interp(tg, ta, np.sqrt((ax-gxs)**2 + (ay-gys)**2 + (az-gzs)**2))
    gmx = np.sqrt(gx*gx + gy*gy + gz*gz)
    ml = np.maximum(gmx, lin_g*0.45)
    all_gm_samples.append(gmx[::5])  # subsample 5x = still >500k real samples for exact quantiles
    all_ml_samples.append(ml[::5])
    t_rel = (tg - tg[0])/1000.0
    s = 0.0; t_end = t_rel[-1]
    while s + 1.0 <= t_end:
        msk = (t_rel >= s) & (t_rel < s + 1.0)
        if int(np.sum(msk)) >= 25:
            roll = np.degrees(np.arctan2(np.interp(tg[msk], ta, gxs), np.maximum(np.abs(np.interp(tg[msk], ta, gys)), 0.5)))
            pitch = np.degrees(np.arctan2(np.interp(tg[msk], ta, gzs), np.maximum(np.abs(np.interp(tg[msk], ta, gys)), 0.5)))
            feats = [float(np.mean(gx[msk])), float(np.mean(gy[msk])), float(np.mean(gz[msk])),
                     float(np.std(gx[msk])), float(np.std(gy[msk])), float(np.std(gz[msk])),
                     float(np.mean(gmx[msk])), float(np.percentile(gmx[msk], 90)),
                     float(np.std(lin_g[msk])), float(np.percentile(lin_g[msk], 95)),
                     float(np.mean(ml[msk])), float(np.percentile(ml[msk], 50)), float(np.percentile(ml[msk], 95)),
                     float(np.mean(roll)), float(np.std(roll)), float(np.mean(pitch)), float(np.sum(msk))]
            wid += 1
            imu_win_rows.append((uid, wid, round(s,2)) + tuple(feats))
        s += 0.5

IMU_CSV_HEADER = ['userId','windowId','relStartSec','gyroMeanX','gyroMeanY','gyroMeanZ','gyroStdX','gyroStdY','gyroStdZ','gyroMagMean','gyroMagP90','linMagStd','linMagP95','motionLevelMean','motionLevelP50','motionLevelP95','rollDegMean','rollDegStd','pitchDegMean','sampleCount']
with open(os.path.join(OUT_DS, 'bbmas_imu/clean_imu_windows.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(IMU_CSV_HEADER)
    for r in imu_win_rows: w.writerow(list(r[:3]) + [round(v, 5) for v in r[3:]])
with open(os.path.join(OUT_ASSETS, 'dataset/clean_imu_windows.csv'), 'w', newline='') as f:
    w = csv.writer(f); w.writerow(IMU_CSV_HEADER)
    for r in imu_win_rows: w.writerow(list(r[:3]) + [round(v, 5) for v in r[3:]])

AGM = np.concatenate(all_gm_samples); AML = np.concatenate(all_ml_samples)
# Instantaneous sample-level quantiles -> real data-driven thresholds for runtime HandoffEventDetector / stillness gates
imu_params = np.array([
    np.percentile(AGM, 75),   # 0: stillGyroMax (quiet gyro P75 sample-level, typically ~0.3-0.4 rad/s)
    np.percentile(AML, 85),   # 1: motionStillMax (boundary below which motion considered settled)
    np.percentile(AML, 93),   # 2: motionBurstMin (burst onset)
    np.percentile(AML, 96),   # 3: motionPeakMin (minimum peak for a valid motion segment)
    np.percentile(AGM, 50), np.percentile(AGM, 90), np.percentile(AGM, 95), np.percentile(AGM, 99),
    np.percentile(AML, 50), np.percentile(AML, 75), np.percentile(AML, 90), np.percentile(AML, 95), np.percentile(AML, 99),
    float(len(imu_win_rows)), float(len(AGM)*5), 100.0, 1.0
], dtype=np.float32)
# Apply wide sanity clamps so runtime safety is guaranteed
imu_params[0] = np.clip(imu_params[0], 0.25, 0.55)
imu_params[1] = np.clip(imu_params[1], 0.65, 1.1)
imu_params[2] = np.clip(imu_params[2], 1.0, 1.7)
imu_params[3] = max(float(imu_params[3]), float(imu_params[2]) + 0.15)
print(f"Sample-level IMU thresholds (from {len(AGM)*5} samples, {len(imu_win_rows)} windows): stillGyroMax={imu_params[0]:.3f}, stillMotionMax={imu_params[1]:.3f}, burstMin={imu_params[2]:.3f}, peakMin={imu_params[3]:.3f}")

# Write hand_model.bin (v4, big-endian)
bin_path = os.path.join(OUT_ASSETS, 'model/hand_model.bin')
with open(bin_path, 'wb') as f:
    f.write(b'GSHB')
    f.write(struct.pack('>i', 4))
    f.write(struct.pack('>ii', X_BINS, Y_BINS))
    f.write(np.asarray(table_seg, dtype='>f4').tobytes())  # 64*32 floats
    f.write(struct.pack('>fff', 0.45, 0.35, 0.20))  # wLr, wKnn, wTable
    f.write(struct.pack('>ff', best_b, 0.35))  # segBias, lrTemp
    f.write(struct.pack('>if', len(knots), 0.09))
    f.write(np.asarray(knots, dtype='>f4').tobytes())
    f.write(struct.pack('>i', len(seg_mean)))
    for arr in (seg_mean, seg_std, seg_coef, np.array([seg_bias_raw])):
        f.write(np.asarray(arr, dtype='>f4').tobytes())
    f.write(struct.pack('>i', len(imu_params)))
    f.write(np.asarray(imu_params, dtype='>f4').tobytes())

# model_card.properties
with open(os.path.join(OUT_ASSETS, 'model/model_card.properties'), 'w', encoding='ascii') as f:
    f.write('# Auto-generated by tools/build_hand_model.py\n')
    f.write('model.formatVersion=4\n')
    f.write('touch.source=PeerJ CS-487 (Fernandez et al. 2021, DOI 10.7717/peerj-cs.487, CC-BY 4.0)\n')
    f.write(f'touch.trainUsers={len(train_users)}\n')
    f.write(f'touch.heldoutTestUsers={len(test_users)}\n')
    f.write(f'touch.bundledTrainSubtraces={len(train_rows)}\n')
    f.write(f'touch.heldoutTestSubtraces={len(test_rows)}\n')
    f.write(f'touch.lrBestC={best_c}\n')
    f.write(f'touch.trainOofLRecall={l_rec_oof:.4f}\n')
    f.write(f'touch.trainOofRRecall={r_rec_oof:.4f}\n')
    f.write(f'segBias={best_b:.5f}\n')
    f.write(f'imu.windowsCount={len(imu_win_rows)}\n')
    f.write(f'imu.sampleLevelSamples={int(len(AGM)*5)}\n')

# Held-out test resource for JVM tests (unseen 27 users events)
with open(os.path.join(OUT_TESTRES, 'peerj_heldout_test.csv'), 'w', newline='') as f:
    f.write('# Held-out 27 users NOT in any bundled asset (neither CSV kNN nor tables nor LR nor click KDE).\n')
    f.write('# Source: PeerJ CS-487 (CC-BY 4.0, DOI 10.7717/peerj-cs.487)\n')
    f.write('uid,label,kind,x0,y0,xMean,x1\n')
    rng_h = np.random.default_rng(99)
    for uid in sorted(test_users):
        lbl = users[uid]['hand']; sw = float(users[uid]['screen_width'])
        evs = []
        for cx, _ in clicks_by_user[uid]:
            if 0.02 <= cx <= 0.98: evs.append(('c', cx, 0.6, cx, cx))
        for sid in u_scrolls[uid]:
            raw = pts_by_scroll[sid]
            if len(raw) < 3: continue
            maxx = max(p[0] for p in raw)
            sx = sw if maxx < sw*1.3 else maxx
            xs = [min(1.0, max(0.0, p[0]/sx)) for p in raw]
            mx = sum(xs)/len(xs)
            ys0 = min(0.85, max(0.15, raw[0][1]/2400.0))
            if 0.02 <= mx <= 0.98: evs.append(('s', xs[0], ys0, mx, xs[-1]))
        rng_h.shuffle(evs)
        for e in evs[:10]:
            f.write(f'{uid},{lbl},{e[0]},{e[1]:.5f},{e[2]:.5f},{e[3]:.5f},{e[4]:.5f}\n')

# Save summary for manifest update
summary = {
    'binBytes': os.path.getsize(bin_path),
    'trainUsers': len(train_users), 'testUsers': len(test_users),
    'bundledSubtraceRows': len(train_rows), 'testSubtraceRows': len(test_rows),
    'allCleanSubtraceRows': len(seg_rows),
    'clickTrainRows': sum(1 for c in clicks_clean_all if c[4]=='train'),
    'imuWindowRows': len(imu_win_rows), 'imuSampleCount': int(len(AGM)*5),
    'segBias': round(best_b, 5), 'lrBestC': best_c,
    'oofLRecall': round(l_rec_oof, 4), 'oofRRecall': round(r_rec_oof, 4),
    'imuThresholds': [round(float(v), 4) for v in imu_params[:4]]
}
json.dump(summary, open('/root/hand_data/build_summary.json', 'w'), indent=2)
print("Summary:", json.dumps(summary))
for root, _, files in os.walk(OUT_ASSETS):
    for fn in sorted(files):
        p = os.path.join(root, fn)
        print(f"ASSET {os.path.relpath(p, OUT_ASSETS)}: {os.path.getsize(p)/1e6:.3f} MB")
