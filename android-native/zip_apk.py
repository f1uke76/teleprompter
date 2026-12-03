"""把 classes.dex 与各 ABI 的 .so 塞进 base.apk（aapt2 link 产物）。"""
import os
import shutil
import sys
import zipfile

build = sys.argv[1]
libs = sys.argv[2]
abis = [a for a in sys.argv[3].split(',') if a]

base = os.path.join(build, 'base.apk')
dst = os.path.join(build, 'full.apk')
shutil.copyfile(base, dst)

n = 0
with zipfile.ZipFile(dst, 'a', zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(build, 'dex', 'classes.dex'), 'classes.dex')
    for abi in abis:
        d = os.path.join(libs, abi)
        if not os.path.isdir(d):
            continue
        for fn in sorted(os.listdir(d)):
            if fn.endswith('.so'):
                z.write(os.path.join(d, fn), 'lib/%s/%s' % (abi, fn))
                n += 1
print('dex + %d so -> %s' % (n, dst))
