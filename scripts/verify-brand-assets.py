#!/usr/bin/env python3
"""Reject invalid PNGs or corrupt APK payloads; preserve the original packaged artwork."""
import pathlib, struct, sys, zlib, zipfile
ROOT=pathlib.Path("app/src/main")
def png(data,label):
    assert data[:8] == b"\x89PNG\r\n\x1a\n", label + ": not PNG"
    offset=8; seen=False; dims=None
    while offset+12<=len(data):
        n=struct.unpack(">I",data[offset:offset+4])[0]; chunk=data[offset+4:offset+8+n]
        assert len(chunk)==n+4 and offset+12+n<=len(data),label+": truncated"
        assert zlib.crc32(chunk)&0xffffffff==struct.unpack(">I",data[offset+8+n:offset+12+n])[0],label+": CRC"
        if chunk[:4]==b"IHDR":
            assert n==13 and min(struct.unpack(">II",chunk[4:12]))>0,label+": dimensions"
            seen=True; dims=struct.unpack(">II",chunk[4:12])
        offset+=12+n
        if chunk[:4]==b"IEND":
            assert seen and offset==len(data),label+": trailing bytes"
            return dims
    raise AssertionError(label+": no IEND")
files=[ROOT/"assets/brand-logo.png"]+list((ROOT/"res").rglob("*.png"))
assert len(files)>=8
for p in files: png(p.read_bytes(),str(p))
if len(sys.argv)>1:
    with zipfile.ZipFile(sys.argv[1]) as z:
        assert z.testzip() is None,"APK ZIP corruption"
        asset=z.read("assets/brand-logo.png")
        assert asset == (ROOT/"assets/brand-logo.png").read_bytes(), "packaged logo differs from original"
        sizes=[]
        for name in z.namelist():
            if name.lower().endswith(".png"):
                sizes.append(png(z.read(name),name))
        for edge in (48,72,96,144,192,256,512):
            assert (edge,edge) in sizes, "missing packaged branding size "+str(edge)
        print("Verified all",len(sizes),"packaged PNGs, including all launcher densities")
print("Brand PNG and package integrity checks passed")
