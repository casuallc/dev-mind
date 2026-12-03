# CAP-42 E2E：每用户固定工作区 + 手动收口（协议 v7 workspaceOwner / workspace_finalize 帧）
# 前置：app 新版已起（默认 :8080，可用 DEVMIND_SERVER=http://localhost:18080 指到独立实例），
# devmind-agent-runner/target/devmind-agent-runner.jar 已构建。
# 脚本自建节点并 Popen 起 runner（tmp/runner-cap42 独立 jar 副本），独立 E2E 用户确保
# 工作区归属隔离；远端用 file:// bare 库（免凭证通道）。运行产物全部落 tmp/（gitignored）。
#
# 覆盖（2026-09-22 起适配 CAP-51 keyed 布局 worktrees/sid-<sid>；sid- 键独占，
# 旧「同 (项目,用户) 占用冲突 409」语义已废——需求级互斥见 cap52_e2e.py）：
#   1. 会话工作区落 <proj>/<user>/{main,worktrees/sid-*} 布局；结束（finish）不 push 不删；
#   2. finalize：合并到基线 + push 基线与会话分支 + workspace_state=FINALIZED；
#      keyed 收口保留工作树并 ff 前进到新基线；重复收口 409；
#      merge --ff 收口：基线可快进则快进、不留收口合并点（分叉时的合并提交署名=操作者
#      身份 CAP-24 FR-06，由 RunnerWorkspaceTest 钉死）；
#      （协议 v19）deleteRemoteBranch=true 收口后远端会话分支被删（不再为 diff 保留）；
#   3. 负例：脏工作区不 discard → 409；discard 后合并冲突 → 409 工作区保留；
#      本地解冲突后重试收口成功；
#   4. 删除会话释放固定工作区（FR-09，协议 v9 workspace_release）：目录+本地分支释放、
#      远端不动；节点离线时删除 409 阻断（fail-visible）；
#   5. 平台物化文件不进版本控制回归（2026-09-21 事故）：仓库跟踪的 CLAUDE.md 被注入改写
#      + .devmind/ 未跟踪 → 干净会话收口被「未提交改动」挡住。断言物化后 worktree 仍
#      git 干净、CLAUDE.md 一字节不动、零改动会话不勾 discard 也能收口，基线无平台文件。
import json
import os
import pathlib
import shutil
import subprocess
import sys
import time
import urllib.error
import urllib.request

SERVER = os.environ.get('DEVMIND_SERVER', 'http://localhost:8080')  # 可指到独立实例，不打扰本机开发环境
BASE = SERVER + '/api'
WS_URL = SERVER.replace('http://', 'ws://').replace('https://', 'wss://') + '/ws/agent'
ROOT = pathlib.Path(__file__).resolve().parents[3]
TMP = ROOT / 'tmp'
RUNNER_DIR = TMP / 'runner-cap42'
WS = RUNNER_DIR / 'workspaces'
SEED = TMP / 'e2e-cap42' / 'seed'
JAR = ROOT / 'devmind-agent-runner' / 'target' / 'devmind-agent-runner.jar'
JAVA21 = r'C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot\bin\java.exe'
MARK = 'cap42-' + str(int(time.time()))[-6:]
# 远端 bare 库路径参与服务端克隆目录哈希（data/repositories/_global/origin-<hash>）：
# 每轮用唯一路径，避免上一轮残留的克隆目录让本轮 clone 直接失败（"destination already exists"）
ORIGIN = TMP / 'e2e-cap42' / f'origin-{MARK}.git'
S1_CHANGE = 'change-s1 ' + MARK  # origin 跨轮复用，产出内容须每轮唯一否则 add 后无 diff
SEED_CLAUDE_MD = '# 仓库自有说明 ' + MARK + '\n'  # 被跟踪的 CLAUDE.md（事故现场条件）
E2E_USER = {'username': 'u' + str(int(time.time()))[-8:], 'password': 'cap42123456',
            'role': 'DEVELOPER', 'displayName': 'CAP42 E2E'}


def call(method, path, body=None, token=None, expect=200):
    req = urllib.request.Request(
        BASE + path,
        method=method,
        data=json.dumps(body).encode() if body is not None else None,
        headers={'Content-Type': 'application/json', **({'Authorization': 'Bearer ' + token} if token else {})},
    )
    try:
        with urllib.request.urlopen(req) as r:
            return r.status, json.loads(r.read().decode() or 'null')
    except urllib.error.HTTPError as e:
        payload = e.read().decode()
        if e.code != expect:
            raise AssertionError(f'{method} {path} -> {e.code} (expect {expect}): {payload[:400]}')
        try:
            return e.code, json.loads(payload or 'null')
        except json.JSONDecodeError:
            return e.code, payload


def ok(cond, msg):
    print(('PASS ' if cond else 'FAIL ') + msg)
    if not cond:
        sys.exit(1)


def wait(cond, what, timeout=60):
    t0 = time.time()
    while time.time() - t0 < timeout:
        v = cond()
        if v:
            return v
        time.sleep(1)
    raise AssertionError(f'超时等待: {what}')


def login(u, p):
    _, r = call('POST', '/auth/login', {'username': u, 'password': p})
    return r.get('accessToken') or r.get('token')


def git(*args, cwd=None, check=True):
    r = subprocess.run(['git', *(str(a) for a in args)], cwd=cwd or TMP,
                       capture_output=True, text=True, encoding='utf-8', errors='replace')
    if check and r.returncode != 0:
        raise AssertionError(f'git {args} failed: {r.stdout}{r.stderr}')
    return (r.stdout + r.stderr).strip()


def commit(cwd, msg):
    git('add', '-A', cwd=cwd)
    git('-c', 'user.email=e2e@t', '-c', 'user.name=e2e', 'commit', '-m', msg, cwd=cwd)


def rm_rf(p):
    """Windows 下 git 对象只读（0444），rmtree 默认删不掉 → 去只读后重试。"""
    def _fix(fn, path, _exc):
        os.chmod(path, 0o777)
        fn(path)
    shutil.rmtree(p, onexc=_fix)


def wait_terminal(sid, token):
    return wait(lambda: (lambda s: s if s.get('status') in
                ('DONE', 'FAILED', 'TERMINATED', 'SUSPENDED') else None)
                (call('GET', f'/sessions/{sid}', token=token)[1]),
                f'会话 {sid} 终态', 60)


if not JAR.exists():
    sys.exit(f'runner jar 不存在: {JAR}（先 mvn -pl devmind-agent-runner -am package -DskipTests）')

# 0. 管理员：建节点 + 设默认 + runner 配置（workspaceRoot 指向 tmp）
admin = login('admin', 'admin123')
# 记下现有默认节点：本脚本会把它改成自己的临时节点，收尾必须还原，
# 否则留一个已下线节点当平台默认 → 后续任何未显式指定节点的会话 409
prev_default = next((n['id'] for n in call('GET', '/agent-nodes', token=admin)[1]
                     if n.get('isDefault')), None)
pid = None  # 供 finally 清理（try 内才赋值，中途失败时可能仍是 None）
_, issued = call('POST', '/agent-nodes', {'name': MARK, 'labels': ''}, admin)
node_id = issued['node']['id']
call('POST', f'/agent-nodes/{node_id}/default', token=admin)
RUNNER_DIR.mkdir(parents=True, exist_ok=True)
shutil.copy(JAR, RUNNER_DIR / 'devmind-agent-runner.jar')
(RUNNER_DIR / 'agent.properties').write_text(
    f'serverUrl={WS_URL}\n'
    f"token={issued['token']}\n"
    'executor=fake\n'
    f'workspaceRoot={WS.as_posix()}\n',
    encoding='utf-8')
runner = subprocess.Popen(
    [JAVA21, '-jar', str(RUNNER_DIR / 'devmind-agent-runner.jar'), str(RUNNER_DIR / 'agent.properties')],
    stdout=open(RUNNER_DIR / 'runner.log', 'w', encoding='utf-8'),
    stderr=subprocess.STDOUT)
try:
    wait(lambda: next((n for n in call('GET', '/agent-nodes', token=admin)[1]
                       if n['id'] == node_id and n['status'] == 'ONLINE'), None),
         '节点上线', 40)
    print(f'[0] 节点 {node_id} + runner 上线')

    # 1. E2E 用户 + file:// bare 远端（种 README 到 main）
    call('POST', '/auth/users', E2E_USER, admin)
    user = login(E2E_USER['username'], E2E_USER['password'])
    ORIGIN.parent.mkdir(parents=True, exist_ok=True)
    if not ORIGIN.exists():
        git('init', '--bare', '-b', 'main', ORIGIN)
    rm_rf(SEED)
    git('clone', ORIGIN, SEED)
    (SEED / 'README.md').write_text('# cap42 e2e ' + MARK + '\n', encoding='utf-8')
    (SEED / 'CLAUDE.md').write_text(SEED_CLAUDE_MD, encoding='utf-8')
    commit(SEED, 'init')
    git('push', 'origin', 'main', cwd=SEED)

    # 2. 项目（CLONE file:// 远端）待 READY
    _, proj = call('POST', '/projects', {
        'name': MARK, 'sourceType': 'CLONE',
        'remoteUrl': ORIGIN.as_uri(), 'defaultBranch': 'main', 'tags': [],
    }, user)
    pid = proj['id']
    wait(lambda: call('GET', f'/projects/{pid}', token=user)[1].get('cloneStatus') == 'READY' or None,
         '项目克隆 READY', 90)
    print(f'[1] 项目 {pid} READY')

    # 1b. 带 extraContextMd 的场景：让会话上下文非空（否则不物化，回归测不到）。
    #     （知识库模块已下线，原项目级知识条目注入改为场景注入）
    injection_md = '平台注入回归 ' + MARK
    _, scen = call('POST', '/scenarios', {
        'code': 'cap42sc-' + MARK, 'name': MARK + ' 场景', 'scope': 'GLOBAL',
        'promptSkeleton': '任务：{{task}}', 'extraContextMd': injection_md,
    }, admin)
    scen_code = 'cap42sc-' + MARK
    scen_id = scen['id']
    print(f'[1b] 场景 {scen_code}（会话上下文非空）')

    uroot = WS / pid / E2E_USER['username']

    # 3. 会话 1：固定布局落盘（缓存 main + 固定 worktree worktrees/sid-<sid>，CAP-51 布局）
    _, s1 = call('POST', '/sessions', {'projectId': pid, 'taskSpec': 'CAP-42 E2E 会话1',
                                       'scenarioCode': scen_code}, user)
    sid1 = s1['id']
    work1 = uroot / 'worktrees' / f'sid-{sid1}'
    wait(lambda: (work1 / '.git').exists() or None, '固定 worktree 物化', 30)
    ok((uroot / 'main' / '.git').is_dir(), f'克隆缓存落 {uroot}/main')
    ok(s1.get('workspaceState') == 'OPEN', f'新会话 workspaceState=OPEN: {s1.get("workspaceState")}')

    # 2b. 平台物化对 git 不可见（2026-09-21 事故回归：注入改写被跟踪 CLAUDE.md +
    #     .devmind/ 未跟踪 → 恒脏 → 零改动会话也收不了口）
    wait(lambda: (work1 / 'CLAUDE.local.md').exists() or None, '平台注入物化', 30)
    ok(injection_md in (work1 / 'CLAUDE.local.md').read_text(encoding='utf-8'),
       '注入块落 CLAUDE.local.md')
    ok((work1 / 'CLAUDE.md').read_text(encoding='utf-8').replace('\r\n', '\n') == SEED_CLAUDE_MD,
       '仓库自带的 CLAUDE.md 一字节不动（claude 自己会读它）')
    # CAP-53：claude cwd 上抬到 <proj>/<user> 根，settings 落 cwd（共享）而非代码目录
    ok((uroot / '.claude' / 'settings.local.json').is_file(), '权限白名单已物化（cwd 根 .claude）')
    dirty = git('status', '--porcelain', cwd=work1)
    ok(dirty == '', f'物化后 worktree 必须 git 干净（实际: {dirty!r}）')
    ok('CLAUDE.local.md' in git('check-ignore', '-v', 'CLAUDE.local.md', cwd=work1),
       '平台物化路径已进 info/exclude（agent「git add -A」也扫不进分支）')
    (work1 / 'code.txt').write_text(S1_CHANGE + '\n', encoding='utf-8')
    commit(work1, 'work s1')
    print(f'[2] 会话1 {sid1} 固定工作区就绪 + 提交一笔；平台物化对 git 不可见 OK')

    # 4. finish：不 push 不删（工作区保留、远端无会话分支）
    call('POST', f'/sessions/{sid1}/finish', token=user)
    wait_terminal(sid1, user)
    ok(work1.is_dir(), 'finish 后固定 worktree 保留')
    ls = git('ls-remote', ORIGIN, f'refs/heads/feature/{sid1}')
    ok(ls == '', 'finish 后远端无会话分支（未自动 push）')

    # 5.（CAP-51 后废止）无需求会话是 sid- 键独占工作树，同 (项目,用户) 不再互斥——
    #    需求级互斥由 cap52_e2e.py 覆盖

    # 6. 手动收口：合并 + push + FINALIZED；CAP-51 keyed 收口<b>保留</b>工作树并 ff 前进到新基线
    _, ack = call('POST', f'/sessions/{sid1}/finalize', {}, user)
    ok(ack.get('ok') is True, f"finalize ok: {ack.get('detail')}")
    ok(git('show', 'main:code.txt', cwd=ORIGIN).strip() == S1_CHANGE, '基线含会话产出 code.txt')
    # merge --ff 收口：基线未分叉 → 快进不留收口合并点（HEAD=会话工作提交，署名沿用）；
    # 基线分叉时的合并提交以操作者身份署名（CAP-24 FR-06，RunnerWorkspaceTest 钉死）
    head_s = git('log', '-1', '--format=%s', 'main', cwd=ORIGIN)
    ok(head_s == 'work s1', f'基线快进后会话提交即 HEAD（实际: {head_s}）')
    ok('收口' not in git('log', '--oneline', 'main', cwd=ORIGIN), '可快进时基线不留收口合并提交')
    tree = git('ls-tree', '-r', '--name-only', 'main', cwd=ORIGIN).split('\n')
    ok('CLAUDE.local.md' not in tree and not any(p.startswith('.devmind/') for p in tree),
       f'平台物化文件不得合入基线: {[p for p in tree if "CLAUDE" in p or p.startswith(".devmind")]}')
    ok(git('show', 'main:CLAUDE.md', cwd=ORIGIN).strip() == SEED_CLAUDE_MD.strip(),
       '基线 CLAUDE.md 仍为仓库自有内容')
    ok(git('ls-remote', ORIGIN, f'refs/heads/feature/{sid1}') != '', '会话分支已推送远端（diff 链路）')
    # keyed 收口保留工作树且 ff 前进到新基线（HEAD = 新基线 = 会话工作提交）
    ok(work1.is_dir(), 'keyed 收口后工作树保留（CAP-51）')
    ok(git('rev-parse', 'HEAD', cwd=work1) == git('rev-parse', 'main', cwd=ORIGIN),
       '工作树已 ff 前进到新基线')
    _, v1 = call('GET', f'/sessions/{sid1}', token=user)
    ok(v1.get('workspaceState') == 'FINALIZED', f"workspaceState=FINALIZED: {v1.get('workspaceState')}")
    st, r = call('POST', f'/sessions/{sid1}/finalize', {}, user, expect=409)
    ok(st == 409, '重复收口 409')
    print('[3] 会话1 收口闭环 OK')

    # 7. 会话 2：脏工作区 + 合并冲突两负例
    _, s2 = call('POST', '/sessions', {'projectId': pid, 'taskSpec': 'CAP-42 E2E 会话2'}, user)
    sid2 = s2['id']
    work2 = uroot / 'worktrees' / f'sid-{sid2}'
    wait(lambda: (work2 / '.git').exists() or None, '会话2 worktree 物化', 30)
    # 会话分支改 README（与基线冲突方向）；基线同时被他人推进
    (work2 / 'README.md').write_text('session-change\n', encoding='utf-8')
    commit(work2, 'work s2')
    git('pull', '--rebase', 'origin', 'main', cwd=SEED)  # 吸收会话1收口合入的提交
    (SEED / 'README.md').write_text('other-change\n', encoding='utf-8')
    commit(SEED, 'other')
    git('push', 'origin', 'main', cwd=SEED)
    # 留一个未提交脏文件
    (work2 / 'dirty.txt').write_text('uncommitted\n', encoding='utf-8')
    call('POST', f'/sessions/{sid2}/finish', token=user)
    wait_terminal(sid2, user)

    # 7a. 脏工作区不 discard → 409「未提交改动」，现场保留
    st, r = call('POST', f'/sessions/{sid2}/finalize', {}, user, expect=409)
    ok(st == 409 and '未提交改动' in json.dumps(r, ensure_ascii=False),
       f'脏工作区 409: {json.dumps(r, ensure_ascii=False)[:120]}')
    ok((work2 / 'dirty.txt').exists(), '失败后脏文件保留')

    # 7b. discard 后撞合并冲突 → 409「冲突」，工作区保留
    st, r = call('POST', f'/sessions/{sid2}/finalize', {'discardChanges': True}, user, expect=409)
    ok(st == 409 and '冲突' in json.dumps(r, ensure_ascii=False),
       f'合并冲突 409: {json.dumps(r, ensure_ascii=False)[:150]}')
    ok(work2.is_dir() and not (work2 / 'dirty.txt').exists(), '冲突失败：工作区保留且脏文件已被 discard')
    ok(git('show', 'main:README.md', cwd=ORIGIN).strip() == 'other-change', '冲突时基线未被污染')

    # 7c. 本地解冲突（merge FETCH_HEAD 进会话分支）后重试收口 → 成功
    git('fetch', ORIGIN.as_uri(), 'main', cwd=work2)
    git('merge', 'FETCH_HEAD', cwd=work2, check=False)  # 冲突
    (work2 / 'README.md').write_text('resolved\n', encoding='utf-8')
    commit(work2, 'resolve conflict')
    _, ack2 = call('POST', f'/sessions/{sid2}/finalize', {}, user)
    ok(ack2.get('ok') is True, f"解冲突后重试收口 ok: {ack2.get('detail')}")
    ok(git('show', 'main:README.md', cwd=ORIGIN).strip() == 'resolved', '基线含解冲突结果')
    ok(work2.is_dir(), 'keyed 收口后工作树保留（CAP-51）')

    # 7d.（协议 v19）deleteRemoteBranch=true：合并推送基线后远端会话分支被删
    #     （对照：上面会话1/2 未传该字段 → 远端分支保留供 diff，见 [3] 断言）
    _, s5 = call('POST', '/sessions', {'projectId': pid, 'taskSpec': 'CAP-42 E2E 会话5（删远端分支）'}, user)
    sid5 = s5['id']
    work5 = uroot / 'worktrees' / f'sid-{sid5}'
    wait(lambda: (work5 / '.git').exists() or None, '会话5 worktree 物化', 30)
    (work5 / 'code5.txt').write_text('change-s5 ' + MARK + '\n', encoding='utf-8')
    commit(work5, 'work s5')
    call('POST', f'/sessions/{sid5}/finish', token=user)
    wait_terminal(sid5, user)
    _, ack5 = call('POST', f'/sessions/{sid5}/finalize', {'deleteRemoteBranch': True}, user)
    ok(ack5.get('ok') is True, f"勾选删除远端分支收口 ok: {ack5.get('detail')}")
    ok(git('show', 'main:code5.txt', cwd=ORIGIN).strip() == 'change-s5 ' + MARK, '基线含会话5产出 code5.txt')
    ok(git('ls-remote', ORIGIN, f'refs/heads/feature/{sid5}') == '',
       '勾选后远端会话分支已删（不再为 diff 保留）')
    _, v5 = call('GET', f'/sessions/{sid5}', token=user)
    ok(v5.get('workspaceState') == 'FINALIZED', f"会话5 workspaceState=FINALIZED: {v5.get('workspaceState')}")
    ok(work5.is_dir(), 'keyed 收口后工作树仍保留（只删远端分支）')
    print('[3b] deleteRemoteBranch=true 收口删除远端分支 OK')

    # 8. 删除会话释放固定工作区（FR-09）：目录与本地分支释放、远端不动
    _, s3 = call('POST', '/sessions', {'projectId': pid, 'taskSpec': 'CAP-42 E2E 会话3（删除释放）'}, user)
    sid3 = s3['id']
    work3 = uroot / 'worktrees' / f'sid-{sid3}'
    wait(lambda: (work3 / '.git').exists() or None, '会话3 worktree 物化', 30)
    ok(work3.is_dir(), '删除前固定 worktree 在')
    call('POST', f'/sessions/{sid3}/finish', token=user)
    wait_terminal(sid3, user)
    # 带一个未提交脏文件：释放是丢弃语义，不该被它挡住（与收口不同，无 discardChanges 开关）
    (work3 / 'wip.txt').write_text('discarded\n', encoding='utf-8')
    call('DELETE', f'/sessions/{sid3}', token=user)
    ok(not work3.exists(), '删除会话后固定 worktree 已释放')
    ok(git('branch', '--list', f'feature/{sid3}', cwd=uroot / 'main') == '',
       '本地会话分支已释放（残留分支同样会留成半成品）')
    ok(git('ls-remote', ORIGIN, f'refs/heads/feature/{sid3}') == '', '释放不 push：远端无会话分支')
    call('GET', f'/sessions/{sid3}', token=user, expect=404)
    # 释放后再开会话不受残留目录影响（sid- 键独占，本就走新目录）
    _, s4 = call('POST', '/sessions', {'projectId': pid, 'taskSpec': 'CAP-42 E2E 会话4（释放后可开）'}, user)
    work4 = uroot / 'worktrees' / f'sid-{s4["id"]}'
    wait(lambda: (work4 / '.git').exists() or None, '会话4 worktree 物化', 30)
    ok(work4.is_dir(), '释放后同用户同项目可立即开新会话')
    call('POST', f'/sessions/{s4["id"]}/finish', token=user)
    wait_terminal(s4['id'], user)
    print('[4] 删除会话释放固定工作区 OK')

    # 9. 节点离线时删除必须 409 阻断（fail-visible）：绝不静默跳过释放留下孤儿目录
    runner.terminate()
    runner.wait(timeout=20)
    wait(lambda: next((n for n in call('GET', '/agent-nodes', token=admin)[1]
                       if n['id'] == node_id and n['status'] != 'ONLINE'), None), '节点转 OFFLINE', 40)
    st, r = call('DELETE', f'/sessions/{s4["id"]}', token=user, expect=409)
    # 提示须落在真实原因上：断连会清协议版本记录，先判版本会误报「版本过低，请升级 runner」
    ok(st == 409 and '不在线' in json.dumps(r, ensure_ascii=False),
       f'节点离线删除 409（报「不在线」而非版本过低）: {json.dumps(r, ensure_ascii=False)[:180]}')
    call('GET', f'/sessions/{s4["id"]}', token=user)  # 记录保留，未半删
    ok(work4.is_dir(), '节点离线：目录与会话记录都保留（可待节点上线后重试）')
    print('[5] 节点离线删除 fail-visible OK')

    print('ALL PASS')
finally:
    runner.terminate()
    try:
        runner.wait(timeout=10)
    except subprocess.TimeoutExpired:
        runner.kill()
    # 还原平台默认节点（best-effort，尽力而为地不弄脏环境）
    try:
        call('POST', f'/agent-nodes/{node_id}/unset-default', token=admin)
        if prev_default:
            call('POST', f'/agent-nodes/{prev_default}/default', token=admin)
        print(f'[cleanup] 默认节点已还原（prev={prev_default}）')
    except Exception as ex:
        print(f'[cleanup] 默认节点还原失败，请人工确认: {ex}')
    # 删测试项目（best-effort：留一堆 cap42-* 项目会污染项目列表）
    try:
        if pid:
            call('DELETE', f'/projects/{pid}', token=admin)
            print(f'[cleanup] 测试项目 {pid} 已删')
    except Exception as ex:
        print(f'[cleanup] 项目删除跳过: {ex}')
    # 删注入场景（best-effort）
    try:
        call('DELETE', f'/scenarios/{scen_id}', token=admin)
        print('[cleanup] 注入场景已删')
    except Exception as ex:
        print(f'[cleanup] 场景删除跳过: {ex}')
