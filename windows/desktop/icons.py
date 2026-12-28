"""Rasterize the Android outline icons using librsvg before packaging."""
from pathlib import Path
import ctypes as c
import xml.etree.ElementTree as xml

out=Path(__file__).parent/'src/main/resources'
android='{http://schemas.android.com/apk/res/android}'
svg=c.CDLL('librsvg-2.so.2')
svg.rsvg_handle_new_from_data.restype=c.c_void_p
svg.rsvg_handle_get_pixbuf.restype=c.c_void_p
for name in 'nav_journal nav_home nav_library nav_search nav_settings nav_sources entry_time action_play action_refresh entry_download action_bookmark entry_folder source_wave source_spark track_note entry_theme entry_shield entry_network_quota entry_info'.split():
    paths=xml.parse('app/src/main/res/drawable/'+name+'.xml').getroot()
    for color in ['b6c1cf','b69fff','101624']:
        if color=="b6c1cf" and not name.startswith("nav_"): continue
        if color=="101624" and name not in ("nav_search","entry_download","action_refresh"): continue
        art='<svg xmlns="http://www.w3.org/2000/svg" width="48" height="48" viewBox="0 0 24 24">'
        for p in paths:
            art+=f'<path d="{p.attrib[android+"pathData"]}" stroke="#{color}" fill="none" stroke-width="1.8" stroke-linejoin="round" stroke-linecap="round"/>'
        data=(art+'</svg>').encode()
        handle=svg.rsvg_handle_new_from_data(data,len(data),None)
        pix=svg.rsvg_handle_get_pixbuf(c.c_void_p(handle))
        assert svg.gdk_pixbuf_save(c.c_void_p(pix),str(out/f'{name}-{color}.png').encode(),b'png',None,None)
