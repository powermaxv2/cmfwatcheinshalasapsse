#!/usr/bin/env python3
"""Build dist/cmf-hub.wp2app (needs rustup target thumbv7em-none-eabi + llvm-tools)."""
import os, subprocess, sys, shutil, glob
R=os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(0,os.path.join(R,'tools'))
from wp2apps import icon, package
os.makedirs(f'{R}/dist',exist_ok=True); os.makedirs('/tmp/hub',exist_ok=True)
subprocess.check_call([sys.executable,f'{R}/tools/mkicon.py','/tmp/hub/icon.png'])
ic=f'{R}/dist/cmf-hub.wp2icon'
open(ic,'wb').write(icon.encode(*icon.read_png(open('/tmp/hub/icon.png','rb').read())))
env=dict(os.environ,WP2_ICON=ic)
subprocess.check_call(['cargo','build','--release','-p','cmf-hub'],cwd=f'{R}/watch',env=env)
elf=f'{R}/watch/target/thumbv7em-none-eabi/release/cmf-hub'
sysroot=subprocess.check_output(['rustc','--print','sysroot'],text=True).strip()
oc=shutil.which('llvm-objcopy') or glob.glob(f'{sysroot}/lib/rustlib/*/bin/llvm-objcopy')[0]
subprocess.check_call([oc,'-O','binary','--set-section-flags','.data=alloc,load,contents',elf,'/tmp/hub/app.bin'])
img=open('/tmp/hub/app.bin','rb').read()
assert len(img)<=0x20000,len(img)
eb=open(elf,'rb').read()
entry=package.check_elf(img,eb)
out=package.pack(img,name='cmf-hub',version=6,entry=entry,relocs=package.relocations(eb),abi_minor=package.abi_minor(img,eb))
open(f'{R}/dist/cmf-hub.wp2app','wb').write(out)
print('ok',len(img),len(out))
