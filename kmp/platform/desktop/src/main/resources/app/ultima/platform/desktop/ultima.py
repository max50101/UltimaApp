#!/usr/bin/python3 -I
"""Local terminal commands and offline publication to registered Ultima projects."""
import hashlib
import json
import os
from pathlib import Path
import socket
import stat
import sys
import tempfile
import uuid


USER_CLI = Path.home() / '.local/bin/ultima'
STANDALONE = Path(__file__).resolve() == USER_CLI.resolve()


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


def read_private(path, installing=False):
    # Only use Ultima's own local preferences, never configuration inside a checkout.
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    with os.fdopen(fd, 'rb') as source:
        info = os.fstat(fd)
        if (not stat.S_ISREG(info.st_mode) or info.st_uid != os.getuid()
                or (not installing and info.st_mode & 0o022)):
            sys.exit('Unsafe Ultima settings file: ' + str(path))
        return source.read()


def registered_project():
    # Keep selection precedence in sync with Main.kt and DesktopWorkspaces.
    data = os.getenv('XDG_DATA_HOME', '')
    default = (Path(data) if data.strip() else Path.home() / '.local/share') / 'ultima'
    selected = os.getenv('ULTIMA_DATA_DIR', '')
    if not selected.strip():
        try:
            selected = read_private(default / 'selected-workspace').decode('utf-8')
        except FileNotFoundError:
            selected = str(default)
    if not Path(selected).is_absolute():
        sys.exit('Use an absolute Ultima workspace path.')
    try:
        workspace = Path(selected).resolve(strict=True)
        index = json.loads(read_private(workspace / 'projects.json'))
    except FileNotFoundError:
        sys.exit('No registered projects here. Import the project in Ultima first.')
    if not isinstance(index, dict):
        raise ValueError()
    cwd = Path.cwd()
    matches = {}
    for key, value in index.items():
        project_id = uuid.UUID(key)
        if not isinstance(value, str) or str(project_id) != key or not project_id.int:
            raise ValueError()
        folder = Path(value)
        if not folder.is_absolute() or folder.parent == folder or folder in matches:
            raise ValueError()
        matches[folder] = key
    for folder in (cwd, *cwd.parents):
        if folder in matches:
            if folder.resolve(strict=True) != folder:
                sys.exit('Project moved. Check the folder in Ultima.')
            return workspace, matches[folder], folder
    sys.exit('No registered project contains this folder. Import the project in Ultima first.')


def project_publish(paths):
    workspace, project, folder = registered_project()
    print('Project Results:', folder)
    if not paths:
        return
    root = workspace
    for part in ('results', project):
        root = root / part
        root.mkdir(mode=0o700, exist_ok=True)
        info = root.lstat()
        if (not stat.S_ISDIR(info.st_mode) or info.st_uid != os.getuid()
                or info.st_mode & 0o077 or root.resolve(strict=True) != root):
            sys.exit('Unsafe Results folder. Check ownership and permissions.')
    # The gallery indexes UUID directories only. An incomplete batch stays invisible.
    with tempfile.TemporaryDirectory(prefix='.publishing-', dir=root) as staging:
        batch = Path(staging) / str(uuid.uuid4())
        batch.mkdir(mode=0o700)
        labels = publish(paths, str(batch))
        batch.rename(root / batch.name)
    for label in labels:
        print('Published to project Results:', label)


def install_file(target, content, mode, previous=None):
    target.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    try:
        existing = read_private(target, installing=True)
    except FileNotFoundError:
        existing = None
    if existing is not None:
        if existing == content:
            print('Already installed:', target)
            return
        if not previous or hashlib.sha256(existing).hexdigest() != previous:
            sys.exit('Existing file left unchanged: ' + str(target))
    with tempfile.TemporaryDirectory(dir=target.parent) as temp:
        staged = Path(temp) / target.name
        staged.write_bytes(content)
        staged.chmod(mode)
        if existing is None:
            os.link(staged, target)
        else:
            os.replace(staged, target)
    print('Installed:', target)


def install_skill():
    # Also support installing directly from the source distribution.
    script = Path(__file__).resolve()
    skill = (script.with_name('SKILL.md').read_bytes() if script.name == 'ultima.py'
             else request('results-skill').encode('utf-8'))
    install_file(Path.home() / '.agents/skills/ultima-results/SKILL.md', skill, 0o600,
                 previous='95c8783039dffa22d250c1931cfd833cb6937b27fd252feadd8ff1454e1da470')


def publish(paths, root):
    import unicodedata
    labels = []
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
            labels.append(label)
    return labels


def publish_session(paths, root):
    for label in publish(paths, root):
        print('Published to Results:', label)


def main(args):
    if args == ['install-cli'] and not STANDALONE:
        install_file(USER_CLI, Path(__file__).read_bytes(), 0o700)
        install_skill()
        print('Use ~/.local/bin/ultima if ~/.local/bin is not on PATH. Start a fresh Codex chat.')
    elif args == ['status'] or (len(args) > 1 and args[0] == 'publish'):
        paths = args[1:]
        root = os.getenv('ULTIMA_OUTPUT_DIR')
        if paths[:1] == ['--project']:
            if len(paths) < 2:
                sys.exit('Usage: ultima publish --project FILE...')
            project_publish(paths[1:])
        elif STANDALONE or not root:
            project_publish(paths)
        elif paths:
            publish_session(paths, root)
        else:
            print('Terminal Results:', root)
    elif STANDALONE:
        sys.exit('Usage: ultima status | ultima publish FILE...  (other commands require an Ultima terminal)')
    elif args in (['initialize', 'project'], ['project', 'init']):
        reply = request('project', os.getcwd())
        print(reply)
        if not reply.startswith('Registered '):
            sys.exit(1)
    elif args == ['install-skill']:
        install_skill()
    elif len(args) > 2 and args[0] == 'publish-session':
        # A Codex daemon can inherit an unrelated terminal's environment.
        # An explicit session must never fall back to that environment.
        publish_session(args[2:], request('results-directory', args[1]))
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
        sys.exit('Usage: ultima initialize project | ultima publish FILE... | ultima install-cli | ultima install-skill | ultima files [folder] | ultima preview|send|download FILE | ultima apps | ultima open telegram|chrome|chromium|studio | ultima stop')


try:
    main(sys.argv[1:])
except (KeyboardInterrupt, EOFError):
    print()
except ValueError:
    sys.exit('Invalid input or Ultima project settings.')
except OSError as error:
    if STANDALONE or sys.argv[1:2] in (['publish'], ['status'], ['install-cli'], ['install-skill']):
        sys.exit('Ultima: ' + str(error))
    sys.exit('Ultima session unavailable. Open a new Ultima terminal.')
