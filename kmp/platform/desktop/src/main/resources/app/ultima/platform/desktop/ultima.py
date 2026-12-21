#!/usr/bin/python3 -I
"""Workspace-local client. All paths and device permissions are checked by Ultima."""
import os
import socket
import sys


def request(*parts):
    if any(any(c in part for c in '\t\r\n') for part in parts):
        raise ValueError()
    with socket.socket(socket.AF_UNIX) as client:
        client.settimeout(50)
        client.connect(os.path.join(os.path.dirname(os.path.realpath(__file__)), 'commands.sock'))
        client.sendall('\t'.join(parts).encode())
        client.shutdown(socket.SHUT_WR)
        reply = client.makefile(encoding='utf-8').read(1200000)
        if not reply.endswith('\n'):
            sys.exit('Incomplete reply. Check Inbox or refresh before retrying.')
        return reply[:-1]


def action(op, path, *args):
    return request('file', os.environ.get('ULTIMA_SESSION_ID', ''), op, path, *args)


def preview(path):
    reply = action('preview', path)
    if not reply.startswith('OK\n'):
        print(reply)
        return False
    print(reply[3:])
    return True


def receive(path):
    rows = action('inbox', path).splitlines()
    if rows[0] != 'OK':
        print(rows[0])
        return
    offers = [row.split('\t') for row in rows[1:]]
    if not offers:
        print('Send a file to this host via Inbox, then try again.')
        return
    for i, (_, size, name) in enumerate(offers, 1):
        print(i, name, size, 'bytes')
    choice = input('Save number here (Enter cancels) > ')
    if choice.isdecimal() and 1 <= int(choice) <= len(offers):
        print(action('receive', path, offers[int(choice)-1][0]))


def browse(path):
    page = 0
    while True:
        lines = action('list', path).splitlines()
        if not lines[0].startswith('OK\t'):
            sys.exit(lines[0])
        _, mode, root, path = lines[0].split('\t')
        rows = [line.split('\t') for line in lines[1:]]
        page = min(page, max(0, (len(rows)-1)//12))
        print('\n\033[1;36mUltima Files\033[0m', path, '·', mode, '· page', page+1)
        if len(rows) > 1000:
            print('Listing limited to 1001 entries.')
        for i, (kind, size, name) in enumerate(rows[page*12:page*12+12], page*12+1):
            print('%4d  %10s  %s' % (i, 'folder' if kind == 'D' else size+' B', name))
        print('Number opens · d N downloads via Inbox · .. up · [ ] pages · Enter refresh · q quit')
        if mode == 'write':
            print('u receive upload · n new folder · m N move/rename · x N delete')
        cmd = input('Files > ').strip()
        if cmd == 'q':
            return
        if cmd == '..' and path != root:
            path, page = os.path.dirname(path), 0
        elif cmd in ('[', ']'):
            page = max(0, page + (1 if cmd == ']' else -1))
        elif cmd == 'u' and mode == 'write':
            receive(path)
        elif cmd == 'n' and mode == 'write':
            name = input('New folder name > ')
            if name:
                print(action('mkdir', path, name))
        else:
            op, _, number = cmd.rpartition(' ')
            if not number.isdecimal() or not 1 <= int(number) <= len(rows):
                continue
            kind, _, name = rows[int(number)-1]
            target = os.path.join(path, name)
            if op == 'd' and kind == 'F':
                print(action('send', target))
            elif op == 'm' and mode == 'write':
                dest = input('New name or destination path > ')
                if dest and input('Move %s to %s? Type yes > ' % (target, dest)) == 'yes':
                    print(action('move', target, dest, 'confirm'))
            elif op == 'x' and mode == 'write':
                if input('Permanently delete %s? Type yes > ' % target) == 'yes':
                    print(action('delete', target, 'confirm'))
            elif not op and kind == 'D':
                path, page = target, 0
            elif not op:
                preview(target)
                input('Enter to return > ')


def publish(paths, root):
    import stat
    import tempfile
    import unicodedata
    if not root or not os.path.isdir(root) or os.path.realpath(root) != root:
        sys.exit('Results unavailable. Open a new Ultima terminal.')
    for path in paths:
        name = os.path.basename(path)
        if (name.startswith('.') or len(name.encode()) > 200 or
                any(unicodedata.category(c) in ('Cc', 'Cf', 'Zp', 'Zl') or c in '\\:' for c in name) or
                not stat.S_ISREG(os.lstat(path).st_mode)):
            sys.exit('Publish visible regular files only. Links are not supported.')
        with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), 'rb') as source:
            meta = os.fstat(source.fileno())
            if not stat.S_ISREG(meta.st_mode) or not 0 < meta.st_size <= 67108864:
                sys.exit('Publish files between 1 byte and 64 MiB.')
            if os.path.dirname(os.path.realpath(path)) == root:
                print('Already in Results:', name)
                continue
            with tempfile.NamedTemporaryFile(dir=root, prefix='.publishing-') as staged:
                left = meta.st_size
                while left:
                    block = source.read(min(left, 262144))
                    if not block:
                        sys.exit('File changed while publishing.')
                    staged.write(block)
                    left -= len(block)
                staged.flush()
                stem, ext = os.path.splitext(name)
                for index in range(1000):
                    label = name if not index else f'{stem}-{index}{ext}'
                    if len(label.encode()) > 200:
                        sys.exit('Use a shorter filename.')
                    try:
                        os.link(staged.name, os.path.join(root, label))
                        break
                    except FileExistsError:
                        continue
                else:
                    sys.exit('Too many files with the same name.')
            print('Published to Results:', label)


def main(args):
    if args in (['initialize', 'project'], ['project', 'init']):
        reply = request('project', os.getcwd())
        print(reply)
        if not reply.startswith('Registered '):
            sys.exit(1)
    elif args == ['install-skill']:
        skill = request('results-skill')
        root = os.path.expanduser('~/.agents/skills/ultima-results')
        os.makedirs(root, mode=0o700, exist_ok=True)
        try:
            with open(os.path.join(root, 'SKILL.md'), 'x', encoding='utf-8') as target:
                target.write(skill)
        except FileExistsError:
            sys.exit('The ultima-results skill already exists. No files changed.')
        print('Installed ultima-results for this user. Start a new Codex session to use it.')
    elif len(args) > 1 and args[0] == 'publish':
        publish(args[1:], os.getenv('ULTIMA_OUTPUT_DIR'))
    elif len(args) > 2 and args[0] == 'publish-session':
        # A Codex daemon can inherit an unrelated terminal's environment.
        # An explicit session must never fall back to that environment.
        publish(args[2:], request('results-directory', args[1]))
    elif args == ['files'] or (len(args) == 2 and args[0] == 'files'):
        browse(os.path.abspath(args[1]) if len(args) == 2 else '')
    elif len(args) == 2 and args[0] in ('preview', 'send', 'download'):
        if args[0] == 'preview':
            sys.exit(0 if preview(os.path.abspath(args[1])) else 1)
        reply = action('send', os.path.abspath(args[1]))
        print(reply)
        if not reply.startswith('Queued.'):
            sys.exit(1)
    elif args in (['apps'], ['stop']) or (len(args) == 2 and args[0] == 'open' and args[1] in ('telegram','chrome','chromium','studio')):
        reply = request(' '.join(args))
        print(reply)
        if args[0] == 'open' and not reply.startswith('Sharing '):
            sys.exit(1)
    else:
        sys.exit('Usage: ultima initialize project | ultima publish FILE... | ultima install-skill | ultima files [folder] | ultima preview|send|download FILE | ultima apps | ultima open telegram|chrome|chromium|studio | ultima stop')


try:
    main(sys.argv[1:])
except (KeyboardInterrupt, EOFError):
    print()
except ValueError:
    sys.exit('Invalid input.')
except OSError:
    sys.exit('Ultima session unavailable. Open a new Ultima terminal.')
