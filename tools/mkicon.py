import struct, zlib, sys
N=96
rows=[]
for y in range(N):
    r=b'\0'
    for x in range(N):
        d=((x-47.5)**2+(y-47.5)**2)**.5
        if d>46: px=(0,0,0,0)
        elif d<14: px=(255,255,255,255)
        elif 24<d<30 and not (x>47 and y<47 and abs(x-47)<abs(y-47)+0): px=(215,25,33,255)
        else: px=(20,20,20,255)
        r+=bytes(px)
    rows.append(r)
raw=b''.join(rows)
def ch(t,d): c=struct.pack('>I',len(d))+t+d; return c+struct.pack('>I',zlib.crc32(t+d))
open(sys.argv[1],'wb').write(b'\x89PNG\r\n\x1a\n'+ch(b'IHDR',struct.pack('>IIBBBBB',N,N,8,6,0,0,0))+ch(b'IDAT',zlib.compress(raw))+ch(b'IEND',b''))
