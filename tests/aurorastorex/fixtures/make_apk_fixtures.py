# SPDX-License-Identifier: GPL-3.0-or-later
"""Generate tiny non-installation-test APK ZIPs with binary XML and ephemeral JAR signers.

The committed fixtures are byte-pinned; regeneration deliberately creates new keys.
No private keys are retained. These v1 fixtures are for targetSdk 28, not modern v2+ APKs.
"""
import argparse
import struct
import subprocess
import tempfile
from pathlib import Path
import zipfile

ANDROID = 'http://schemas.android.com/apk/res/android'
IDS = {'versionCode': 0x0101021b, 'minSdkVersion': 0x0101020c,
       'targetSdkVersion': 0x01010270, 'hasCode': 0x0101000c, 'name': 0x01010003}

def chunk(kind, extra=b'', body=b''):
    return struct.pack('<HHI', kind, 8+len(extra), 8+len(extra)+len(body))+extra+body

def manifest(split=None, version=7, package='org.aurx.fixture', utf8=True):
    strings = list(IDS) + [ANDROID, 'android', 'manifest', 'package', package, 'split',
                          'configForSplit', 'uses-sdk', 'application']
    if split is not None: strings.append(split)
    strings = list(dict.fromkeys(strings))
    def idx(s): return -1 if s is None else strings.index(s)
    offsets=[]; content=b''
    for s in strings:
        offsets.append(len(content))
        if utf8:
            b=s.encode('utf8'); assert len(b)<128
            content+=bytes([len(s),len(b)])+b+b'\0'
        else:
            b=s.encode('utf-16le'); content+=struct.pack('<H',len(b)//2)+b+b'\0\0'
    content+=b'\0'*(-len(content)%4)
    pool=chunk(1,struct.pack('<IIIII',len(strings),0,256 if utf8 else 0,28+4*len(strings),0),struct.pack('<'+'I'*len(strings),*offsets)+content)
    resource_map=chunk(0x180,body=struct.pack('<'+'I'*len(IDS),*IDS.values()))
    node=struct.pack('<Ii',1,-1)
    def namespace(kind): return chunk(kind,node,struct.pack('<ii',idx('android'),idx(ANDROID)))
    def attribute(ns,name,value,typ):
        data=idx(value) if typ==3 else value
        return struct.pack('<iiiHBBI',idx(ns),idx(name),idx(value) if typ==3 else -1,8,0,typ,data)
    def element(name, attrs):
        return chunk(0x102,node,struct.pack('<ii6H',-1,idx(name),20,20,len(attrs),0,0,0)+b''.join(attribute(*a) for a in attrs))
    def end(name): return chunk(0x103,node,struct.pack('<ii',-1,idx(name)))
    attrs=[(None,'package',package,3),(ANDROID,'versionCode',version,16)]
    if split is not None: attrs.append((None,'split',split,3))
    body=pool+resource_map+namespace(0x100)+element('manifest',attrs)
    if split is None:
        body+=element('uses-sdk',[(ANDROID,'minSdkVersion',23,16),(ANDROID,'targetSdkVersion',28,16)])+end('uses-sdk')
    body+=element('application',[(ANDROID,'hasCode',0,18)])+end('application')+end('manifest')+namespace(0x101)
    return chunk(3,body=body)

def main():
    parser=argparse.ArgumentParser();parser.add_argument('directory',type=Path); args=parser.parse_args(); args.directory.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(prefix='aurx-fixture-keys-') as tmp:
        keys=[]
        for name in ('primary','foreign'):
            key=Path(tmp)/(name+'.p12'); keys.append(key)
            subprocess.run(['keytool','-genkeypair','-alias','fixture','-keystore',str(key),'-storetype','PKCS12','-storepass','testfixture','-keypass','testfixture','-keyalg','RSA','-keysize','2048','-sigalg','SHA256withRSA','-validity','36500','-dname','CN=AURX Synthetic '+name],check=True)
        for name, split, version, key, utf8 in [('fixture-base.apk',None,7,keys[0],True),('fixture-config.apk','config.en',7,keys[0],False),('fixture-foreign.apk','config.en',7,keys[1],True),('fixture-wrong-version.apk','config.en',8,keys[0],True),('fixture-unsigned.apk','config.en',7,None,True)]:
            out=args.directory/name
            with zipfile.ZipFile(out,'w',zipfile.ZIP_STORED) as z:
                z.writestr('AndroidManifest.xml',manifest(split,version,utf8=utf8))
                z.writestr('assets/fixture.txt','Synthetic test content: '+name)
            if key is not None:
                subprocess.run(['jarsigner','-keystore',str(key),'-storepass','testfixture','-keypass','testfixture','-sigalg','SHA256withRSA','-digestalg','SHA-256',str(out),'fixture'],check=True)
if __name__=='__main__': main()
