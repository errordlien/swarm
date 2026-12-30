"""Runs /code.py in /work the way a notebook does, and finds the files it made."""

import ast
import hashlib
import json
import linecache
import os
import stat
import sys
import traceback

FILES = 20
ONE_FILE = 20 * 1024 * 1024
ALL_FILES = 24 * 1024 * 1024
WORK = "/work"
had = {}


def digest(path):
    with open(path, "rb") as f:
        return hashlib.file_digest(f, "sha256").digest()


def every_file():
    for folder, folders, names in os.walk(WORK):
        folders[:] = sorted(d for d in folders if not d.startswith(".") and d != "__pycache__")
        for name in sorted(names):
            path = os.path.join(folder, name)
            if not name.startswith(".") and stat.S_ISREG(os.lstat(path).st_mode):
                yield path


def shows_charts():
    pyplot = sys.modules.get("matplotlib.pyplot")
    if not pyplot:
        return None

    def show(*_, **__):
        for number in pyplot.get_fignums():
            n = 1
            while os.path.exists(f"{WORK}/chart-{n}.png"):
                n += 1
            pyplot.figure(number).savefig(f"{WORK}/chart-{n}.png", dpi=150, bbox_inches="tight")
        pyplot.close("all")

    pyplot.show = show
    return pyplot


def main():
    os.chdir(WORK)
    sys.path[0] = WORK
    sys.argv = ["code.py"]
    had.update((path, digest(path)) for path in every_file())
    with open("/code.py", encoding="utf-8") as f:
        source = f.read()
    space = {"__name__": "__main__", "__builtins__": __builtins__}
    exit_code = 0
    try:
        try:
            tree = ast.parse(source, "code.py")
            last = tree.body.pop() if tree.body and isinstance(tree.body[-1], ast.Expr) else None
            linecache.cache["code.py"] = (len(source), None, source.splitlines(True), "code.py")
            if "matplotlib" in source:
                import matplotlib.pyplot
                shows_charts()
            exec(compile(tree, "code.py", "exec"), space)
            if last is not None:
                value = eval(compile(ast.Expression(last.value), "code.py", "eval"), space)
                if value is not None:
                    # Pandas and NumPy read better as text, like a notebook shows them.
                    print(value if hasattr(value, "dtype") or hasattr(value, "dtypes") else repr(value))
        finally:
            # A chart that was drawn and never shown or saved is still wanted.
            pyplot = shows_charts()
            if pyplot and pyplot.get_fignums():
                pyplot.show()
    except SystemExit as e:
        if isinstance(e.code, str):
            print(e.code, file=sys.stderr)
        exit_code = e.code if isinstance(e.code, int) else 1 if e.code else 0
    except BaseException:
        kind, error, trace = sys.exc_info()
        # Leave out this file's own lines.
        while trace and trace.tb_frame.f_code.co_filename != "code.py":
            trace = trace.tb_next
        traceback.print_exception(kind, error, trace)
        exit_code = 1
    sys.stdout.flush()
    sys.stderr.flush()
    return exit_code


def made():
    files, left, total = [], [], 0
    for path in every_file():
        size = os.path.getsize(path)
        if path in had and digest(path) == had[path]:
            continue
        if len(files) >= FILES or size > ONE_FILE or total + size > ALL_FILES:
            if len(left) < FILES:
                left.append(path[len(WORK) + 1:])
            continue
        total += size
        files.append(path)
    return json.dumps({"files": files, "left": left})
