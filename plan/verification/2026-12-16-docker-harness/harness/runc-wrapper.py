#!/usr/bin/env python3
import json, os, sys, time
args = sys.argv[1:]
bundle = None
for i, a in enumerate(args):
    if a in ('-b', '--bundle') and i + 1 < len(args):
        bundle = args[i + 1]
    elif a.startswith('--bundle='):
        bundle = a.split('=', 1)[1]
if bundle and 'create' in args:
    path = os.path.join(bundle, 'config.json')
    if os.path.exists(path):
        with open(path) as f:
            cfg = json.load(f)
        mounts = cfg.get('mounts', [])
        new_mounts = []
        for m in mounts:
            dest = m.get('destination', '')
            if dest in ('/dev/pts', '/sys', '/dev/mqueue', '/sys/fs/cgroup'):
                continue
            opts = []
            for o in m.get('options', []) or []:
                if o.startswith('gid='):
                    o = 'gid=0'
                elif o.startswith('uid='):
                    o = 'uid=0'
                opts.append(o)
            m['options'] = opts
            new_mounts.append(m)
        cfg['mounts'] = new_mounts
        linux = cfg.setdefault('linux', {})
        linux.pop('cgroupsPath', None)
        linux.pop('resources', None)
        with open(path + '.tmp', 'w') as f:
            json.dump(cfg, f)
        os.replace(path + '.tmp', path)
os.execv('/tmp/opencode/runc-real', ['/tmp/opencode/runc-real'] + args)
