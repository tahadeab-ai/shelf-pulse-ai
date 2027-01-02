"""Qualification-only AGP File API probe; no product sources or target build."""
import ctypes
import hashlib
import json
import os
import re
import resource
import socket
import stat
import subprocess
import sys
import time
from pathlib import Path

BASE = "ea735dd6d2b9e1f48cf4bdd72f60456fbefdb57e"
BRANCH = "refs/heads/qual/agp-cmake3315-file-api-ea735dd6-v1"
WORKFLOW = ".github/workflows/agp-cmake3315-file-api-qualification.yml"
SCRIPT = "qualifications/agp-cmake3315-file-api/probe.py"
PINS = {".github/workflows/android-ci.yml":"81270136adb23fe0cd0e1e861e60c5d2aa01a96c",".github/workflows/pdf-operator-notes-actual.yml":"1e0ada73cc5ba825b75076ab7ec7b79225745c64",".github/workflows/report-timezone-actual.yml":"8fd040ea89aea68a8215b4c3f677d0d7f066e038","app/build.gradle.kts":"e89839529d1b42a742577c8af615240e69be980b","app/src/main/cpp/CMakeLists.txt":"3ae9ca6f2d80843220c5050a527b246c4ddcab52","app/src/main/cpp/include/bytetrack/bytetrack.h":"85f9fdff7e413460da5df7fb0e12c07477f6c527","app/src/main/cpp/include/bytetrack/kalman_filter.h":"115f91c9c96b100ed260050d0ea08b74f9265adf","app/src/main/cpp/include/bytetrack/strack.h":"bdaa60e2729fc4e50a59e3bcbb0750b4a538e28e","app/src/main/cpp/include/bytetrack_wrapper.h":"544c030fb46cc69565a303b7269f8fa70b5190c6","app/src/main/cpp/include/interfaces.h":"c23c2b50c197969025e1ff39e34a4ae06ef3992d","app/src/main/cpp/include/rgba_preprocess.h":"76796cb1fcb967ba584354c4c7ae6a3d697ff931","app/src/main/cpp/include/rgba_rotation.h":"c193f4af672ff96cc6b02906f23079845667c7db","app/src/main/cpp/include/runtime_candidate_owner.h":"d60d54ef487427714ce33e99664aa06cd37737b6","app/src/main/cpp/include/yolo11_ncnn.h":"d433f3deb40bb0c70bebb0164656e6d8db7153d4","app/src/main/cpp/src/bytetrack_wrapper.cpp":"97046f365f131fa826b5280c175f96771b2aca65","app/src/main/cpp/src/jni_bridge.cpp":"7d8f4370bcc2fb9fb1b32ae3660774e29a8ae8a0","app/src/main/cpp/src/yolo11_ncnn.cpp":"9420b728cec101736b7a2408a6c6b63e3a6fc23e","app/src/main/cpp/tests/test_bytetrack.cpp":"d11643b74cb0adcc99b20031dd8819dcf39ad85f","app/src/main/cpp/tests/test_rgba_preprocess.cpp":"5491daf169098defbe31cf7e00a54b75fcc20fc5","app/src/main/cpp/tests/test_rgba_rotation.cpp":"2efe07ae05268780fdcca06dd94a286a6f734efb","app/src/main/cpp/tests/test_runtime_candidate_owner.cpp":"5e3739231c5fd50ccfd81e272ab5fa40c97e6a34","build.gradle.kts":"0ae4042672f91731280c23922f15ad2094af48d0","gradle.properties":"f6fe20de4a25e1c9758fa7abf1520f6aa1bfaf8f","gradle/libs.versions.toml":"534e620165115c033803a7cf0c8df03364daa68a","gradle/wrapper/gradle-wrapper.properties":"09523c0e5490700d1a647ecf95309b5f7f9a8199","gradlew":"d8e2c38cbf780282d94b8d5310bfc4f9c60df076","settings.gradle.kts":"fa035607800c463563c8da10009a7d3f611c34b6",".gitignore":"032bfb8715381c2909ff22a638538890a727e66f","app/src/main/assets/models/.gitkeep":"b718a3686e1ebb9b263a43427e756be3a504608a","gradle/wrapper/gradle-wrapper.jar":"2c3521197d7c4586c843d1d3e9090525f1898cde"}
SDK = Path("/usr/local/lib/android/sdk")
CMAKE = SDK / "cmake/3.31.5"
NDK = SDK / "ndk/30.0.16248370"
ABIS = ("arm64-v8a", "x86_64")
TASKS = tuple(":app:configureCMakeDebug[" + abi + "]" for abi in ABIS)
GRAPH = "SHELFPULSE_CMAKE3315_CONFIGURE_GRAPH_PASS"
TARGET = "shelfpulse_configure_probe"
MANIFEST = """<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application /></manifest>
"""
SETTINGS = """pluginManagement {
    repositories { google(); mavenCentral() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral() }
}
rootProject.name = "shelfpulse-configure-only"
include(":app")
"""
MODULE = """plugins { id("com.android.application") version "8.7.3" }
android {
    namespace = "com.shelfpulse.configureprobe"
    compileSdk = 35
    buildToolsVersion = "34.0.0"
    ndkVersion = "30.0.16248370"
    defaultConfig {
        applicationId = "com.shelfpulse.configureprobe"
        minSdk = 26
        targetSdk = 35
        ndk { abiFilters.addAll(listOf("arm64-v8a", "x86_64")) }
        externalNativeBuild {
            cmake {
                cppFlags("-std=c++17 -O3")
                arguments("-DANDROID_STL=c++_static", "-DANDROID_ARM_NEON=ON",
                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON")
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.5"
        }
    }
}
"""
CMAKE_LIST = """cmake_minimum_required(VERSION 3.22.1)
project(shelfpulse_configure_only LANGUAGES CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
add_compile_options(-O3 -fvisibility=hidden -fvisibility-inlines-hidden)
add_library(shelfpulse_configure_probe SHARED never_build.cpp)
"""
POISON = "#error SHELFPULSE_CONFIGURE_ONLY_TARGET_MUST_NEVER_COMPILE\n"
INIT = """def wanted = [":app:configureCMakeDebug[arm64-v8a]", ":app:configureCMakeDebug[x86_64]"] as Set
def optional = [":app:preBuild", ":app:preDebugBuild"] as Set
gradle.taskGraph.whenReady { graph ->
    def rows = graph.allTasks.collect { it.path }
    if (rows.size() != rows.toSet().size() || !rows.toSet().containsAll(wanted) ||
        !((wanted + optional).containsAll(rows))) {
        throw new GradleException("SHELFPULSE_CMAKE3315_CONFIGURE_GRAPH_HOLD")
    }
    println("SHELFPULSE_CMAKE3315_CONFIGURE_GRAPH_PASS")
}
"""
FILES = {
    "settings.gradle.kts": SETTINGS,
    "gradle.properties": "org.gradle.jvmargs=-Xmx1536m -Dfile.encoding=UTF-8\norg.gradle.workers.max=2\n",
    "local.properties": "sdk.dir=" + str(SDK) + "\ncmake.dir=" + str(CMAKE) + "\n",
    "configure.init.gradle": INIT,
    "app/build.gradle.kts": MODULE,
    "app/src/main/AndroidManifest.xml": MANIFEST,
    "app/src/main/cpp/CMakeLists.txt": CMAKE_LIST,
    "app/src/main/cpp/never_build.cpp": POISON,
}


def need(ok):
    if not ok:
        raise RuntimeError("QUALIFICATION_HOLD")


def read(path, cap=1048576):
    st = path.lstat()
    need(stat.S_ISREG(st.st_mode) and st.st_nlink == 1 and 0 <= st.st_size <= cap and
         path.resolve(strict=True) == path)
    data = path.read_bytes()
    need(len(data) == st.st_size)
    return data


def unique_json(raw):
    def pairs(rows):
        result = {}
        for k, v in rows:
            need(k not in result)
            result[k] = v
        return result
    return json.loads(raw, object_pairs_hook=pairs,
                      parse_constant=lambda _: (_ for _ in ()).throw(ValueError("nonfinite")))


def git(repo, *args):
    return subprocess.check_output(["/usr/bin/git", "-C", str(repo), *args],
                                   timeout=20, text=True).strip()


def blob(path):
    data = read(path, 2097152)
    return hashlib.sha1(b"blob " + str(len(data)).encode() + b"\0"+data).hexdigest()


def source_guard():
    repo = Path(os.environ["GITHUB_WORKSPACE"]).resolve(strict=True)
    head = git(repo, "rev-parse", "HEAD")
    event = unique_json(read(Path(os.environ["GITHUB_EVENT_PATH"]).resolve(), 2097152))
    need(head == os.environ["GITHUB_SHA"] and git(repo,"rev-list","--parents","-n","1",head)==head+" "+BASE)
    need(event.get("before")=="0"*40 and event.get("after")==head and event.get("ref")==BRANCH and
         event.get("created") is True and event.get("deleted") is False and
         event.get("sender",{}).get("login")=="tahadeab-ai" and event.get("sender",{}).get("id")==298242713)
    need(os.environ["GITHUB_REPOSITORY"]=="tahadeab-ai/shelf-pulse-ai" and
         os.environ["GITHUB_REF"]==BRANCH and os.environ["GITHUB_RUN_ATTEMPT"]=="1" and
         os.environ["GITHUB_EVENT_NAME"]=="push" and os.environ["GITHUB_WORKFLOW_SHA"]==head and
         os.environ["GITHUB_WORKFLOW_REF"]=="tahadeab-ai/shelf-pulse-ai/"+WORKFLOW+"@"+BRANCH)
    need(sorted(git(repo,"diff","--name-status","--no-renames",BASE,head).splitlines())==
         sorted(["A\t"+WORKFLOW,"A\t"+SCRIPT]))
    for p, digest in PINS.items():
        need(git(repo,"rev-parse",BASE+":"+p)==digest and
             git(repo,"rev-parse",head+":"+p)==digest and blob(repo/p)==digest)
    for p in (WORKFLOW,SCRIPT):
        need(not git(repo,"ls-tree",BASE,p) and blob(repo/p)==git(repo,"rev-parse",head+":"+p))
    need(not git(repo,"status","--porcelain","--untracked-files=all","--ignored=matching"))
    for path in (repo/"app/src/main/cpp/third_party",repo/"app/.cxx",repo/"app/build"):
        need(not path.exists() and not path.is_symlink())
    marker=repo/"app/src/main/assets/models/.gitkeep"
    need(list(marker.parent.iterdir())==[marker])
    print("SHELFPULSE_CMAKE3315_PRIMARY_SOURCE_PASS pins=30 delta=2",flush=True)


def owned_root(root, uid):
    need(root.is_absolute() and root.resolve(strict=True)==root and
         root.name.startswith("shelfpulse-cmake3315.") and
         stat.S_ISDIR(root.lstat().st_mode) and root.stat().st_uid==uid and
         stat.S_IMODE(root.stat().st_mode)==0o700)


def trusted_stock(path):
    resolved=path.resolve(strict=True)
    need(resolved==SDK or SDK in resolved.parents)
    for part in [resolved,*resolved.parents]:
        s=part.lstat()
        need(s.st_uid==0 and not (s.st_mode&0o022))
    need(stat.S_ISREG(resolved.lstat().st_mode))
    return resolved


def fixed_version(argv, pattern):
    result=subprocess.run(argv,stdout=subprocess.PIPE,stderr=subprocess.PIPE,timeout=15,
                          env={"PATH":"/usr/bin:/bin","LC_ALL":"C"},check=False)
    need(result.returncode==0 and not result.stderr and 0<len(result.stdout)<=32768 and
         re.search(pattern,result.stdout.decode("utf-8","strict"),re.M))
    return result.stdout


def preflight():
    need(SDK.resolve(strict=True)==SDK and Path(os.environ["ANDROID_HOME"]).resolve(strict=True)==SDK)
    if os.environ.get("ANDROID_SDK_ROOT"):
        need(Path(os.environ["ANDROID_SDK_ROOT"]).resolve(strict=True)==SDK)
    for package,rev in [(CMAKE,"3.31.5"),(NDK,"30.0.16248370"),(SDK/"build-tools/34.0.0","34.0.0")]:
        p=trusted_stock(package/"source.properties")
        need(re.findall(r"^Pkg.Revision\s*=\s*(.+)$",read(p).decode(),re.M)==[rev])
    platform=trusted_stock(SDK/"platforms/android-35/source.properties")
    need(re.findall(r"^AndroidVersion.ApiLevel\s*=\s*(.+)$",read(platform).decode(),re.M)==["35"])
    trusted_stock(SDK/"platforms/android-35/android.jar")
    trusted_stock(NDK/"build/cmake/android.toolchain.cmake")
    cmake=trusted_stock(CMAKE/"bin/cmake")
    ninja=trusted_stock(CMAKE/"bin/ninja")
    clang=trusted_stock(NDK/"toolchains/llvm/prebuilt/linux-x86_64/bin/clang")
    for p in (cmake,ninja,clang): need(os.access(p,os.X_OK))
    fixed_version([str(cmake),"--version"],r"^cmake version 3\.31\.5$")
    fixed_version([str(ninja),"--version"],r"^[0-9]+\.[0-9]+\.[0-9]+$")
    fixed_version([str(clang),"--version"],r"clang version [0-9]+\.")
    curl=Path("/usr/bin/curl")
    st=curl.lstat()
    need(curl.resolve(strict=True)==curl and stat.S_ISREG(st.st_mode) and st.st_uid==0 and not(st.st_mode&0o022))
    raw=fixed_version([str(curl),"-q","--version"],r"^curl [0-9]+\.[0-9]+\.[0-9]+ ")
    version=re.match(rb"curl ([0-9]+)\.([0-9]+)\.([0-9]+) ",raw)
    need(version is not None and tuple(map(int,version.groups()))>=(8,4,0))
    java_root=Path(os.environ["JAVA_HOME"]).resolve(strict=True)
    need(java_root==Path(os.environ["JAVA_HOME_17_X64"]).resolve(strict=True))
    java=(java_root/"bin/java").resolve(strict=True)
    need(java.is_relative_to(java_root) and stat.S_ISREG(java.lstat().st_mode))
    for part in [java,*java.parents]:
        st=part.lstat()
        need(st.st_uid==0 and not(st.st_mode&0o022))
    rv=subprocess.run([str(java),"-version"],capture_output=True,timeout=15,env={"PATH":"/usr/bin:/bin","LC_ALL":"C"})
    need(rv.returncode==0 and not rv.stdout and 0<len(rv.stderr)<=32768 and re.search(rb'version "17\.[0-9.]+',rv.stderr))
    print("SHELFPULSE_CMAKE3315_STOCK_SDK_TOOLCHAIN_PASS",flush=True)


def fixture(root):
    owned_root(root,os.getuid())
    need(root.parent==Path(os.environ["RUNNER_TEMP"]).resolve(strict=True))
    project=root/"project"
    project.mkdir(mode=0o700)
    for rel,content in FILES.items():
        f=project/rel
        f.parent.mkdir(mode=0o700,parents=True,exist_ok=True)
        with f.open("xb") as out: out.write(content.encode())
    for name in ("home","tmp","gradle-home","project-cache"):
        (root/name).mkdir(mode=0o700)
    check_fixture(root)
    print("SHELFPULSE_CMAKE3315_PRIVATE_FIXTURE_PASS",flush=True)


def check_fixture(root):
    project=root/"project"
    for rel,content in FILES.items():
        need(read(project/rel)==content.encode())


def ns_identity(which):
    st=Path("/proc/self/ns/"+which).stat()
    return str(st.st_dev)+":"+str(st.st_ino)


def no_caps():
    values=dict(x.split(":",1) for x in Path("/proc/self/status").read_text().splitlines() if ":" in x)
    need(values["NoNewPrivs"].strip()=="1" and
         all(int(values[k].strip(),16)==0 for k in ("CapInh","CapPrm","CapEff","CapAmb")))


def namespace_child(mode,root,uid,gid,outer_pid,outer_net,java):
    owned_root(root,uid)
    need(os.getpid()==1 and os.getuid()==0 and ns_identity("pid")!=outer_pid)
    need(Path("/proc/1/ns/pid").stat().st_ino==Path("/proc/self/ns/pid").stat().st_ino)
    offline=mode in ("preflight","configure")
    if offline:
        need(ns_identity("net")!=outer_net and socket.if_nameindex()==[(1,"lo")])
    else: need(ns_identity("net")==outer_net)
    os.setgroups([])
    os.setgid(gid)
    os.setuid(uid)
    need(ctypes.CDLL(None,use_errno=True).prctl(38,1,0,0,0)==0)
    no_caps()
    need(os.getuid()==uid and os.getgid()==gid and not os.getgroups())
    os.umask(0o077)
    print("SHELFPULSE_CMAKE3315_NAMESPACE_PASS "+mode,flush=True)
    if mode=="preflight":
        need({p.name for p in Path("/proc").iterdir() if p.name.isdecimal()}=={"1"})
    else:
        check_fixture(root)
        for kind,cap in [(resource.RLIMIT_FSIZE,268435456),(resource.RLIMIT_NOFILE,512)]:
            hard=resource.getrlimit(kind)[1]
            cap=cap if hard==resource.RLIM_INFINITY else min(cap,hard)
            resource.setrlimit(kind,(cap,cap))
        env={"PATH":"/usr/bin:/bin","LANG":"C.UTF-8","LC_ALL":"C.UTF-8",
             "HOME":str(root/"home"),"TMPDIR":str(root/"tmp"),"JAVA_HOME":java,
             "GRADLE_USER_HOME":str(root/"gradle-home"),"ANDROID_HOME":str(SDK),
             "ANDROID_SDK_ROOT":str(SDK)}
        project=root/"project"
        argv=["/bin/bash",str(root/"tool/gradle-8.9/bin/gradle"),*TASKS,
              "--no-daemon","--console=plain","--no-build-cache","--no-configuration-cache",
              "--max-workers=2","--project-cache-dir",str(root/"project-cache"),
              "--init-script",str(project/"configure.init.gradle"),"-Pandroid.builder.sdkDownload=false"]
        if mode=="dry": argv.append("--dry-run")
        else: argv+=["--offline","--rerun-tasks"]
        with (root/(mode+".gradle.log")).open("xb") as output:
            proc=subprocess.Popen(argv,cwd=project,env=env,stdout=output,stderr=subprocess.STDOUT)
            try: rc=proc.wait(timeout=240 if mode=="dry" else 180)
            except subprocess.TimeoutExpired:
                # PID namespace init exits without a receipt; the kernel terminates its namespace members.
                os._exit(2)
        need(rc==0)
        log=read(root/(mode+".gradle.log"),16777216).decode("utf-8","strict").splitlines()
        need(log.count(GRAPH)==1)
        if mode=="configure":
            rows=[x for x in log if x.startswith("> Task ")]
            for task in TASKS:
                need(rows.count("> Task "+task)==1)
            allowed={"> Task "+task for task in TASKS}
            for task in (":app:preBuild",":app:preDebugBuild"):
                allowed.update("> Task "+task+suffix for suffix in (""," UP-TO-DATE"," SKIPPED"," NO-SOURCE"))
            need(all(row in allowed for row in rows))
        deadline=time.monotonic()+8
        while True:
            try:
                while os.waitpid(-1,os.WNOHANG)[0]>0: pass
            except ChildProcessError: pass
            if {p.name for p in Path("/proc").iterdir() if p.name.isdecimal()}=={"1"}: break
            if time.monotonic()>=deadline: os._exit(3)
            time.sleep(0.05)
    print("SHELFPULSE_CMAKE3315_NAMESPACE_CHILDREN_ABSENT_PASS "+mode,flush=True)


def bounded_private_storage(root,active=False):
    count=0
    total=0
    def fail(error):
        if not (active and isinstance(error,FileNotFoundError)): raise error
    for directory, dirs, files in os.walk(root,followlinks=False,onerror=fail):
        for name in dirs+files:
            path=Path(directory)/name
            try: st=path.lstat()
            except FileNotFoundError:
                if active: continue
                raise
            need(not stat.S_ISLNK(st.st_mode))
            if stat.S_ISREG(st.st_mode): total+=st.st_size
            else: need(stat.S_ISDIR(st.st_mode))
            count+=1
            need(count<=100000 and total<=3*1024*1024*1024)


def run_phase(mode,root):
    uid,gid=os.getuid(),os.getgid()
    owned_root(root,uid)
    need(root.parent==Path(os.environ["RUNNER_TEMP"]).resolve(strict=True))
    script=Path(__file__).resolve(strict=True)
    java=str(Path(os.environ["JAVA_HOME"]).resolve(strict=True))
    flags=["--pid","--fork","--kill-child=KILL","--mount-proc"]
    if mode in ("preflight","configure"): flags.append("--net")
    if mode=="configure":
        project=root/"project"
        need(not list(project.rglob("CMakeCache.txt")) and not list(project.rglob("index-*.json")) and
             not list(project.rglob("android_gradle_build.json")))
    # Root-side coreutils timeout owns the exact unshare invocation. An
    # unprivileged outer process must not signal a privileged process group.
    for tool in ("/usr/bin/sudo","/usr/bin/timeout","/usr/bin/unshare","/usr/bin/python3"):
        resolved=Path(tool).resolve(strict=True)
        need(resolved.is_relative_to(Path("/usr/bin")) and stat.S_ISREG(resolved.lstat().st_mode))
        for part in [resolved,*resolved.parents]:
            st=part.lstat()
            need(st.st_uid==0 and not(st.st_mode&0o022))
        need(os.access(resolved,os.X_OK))
    limit=20 if mode=="preflight" else 255 if mode=="dry" else 195
    args=["/usr/bin/sudo","-n","/usr/bin/timeout","--signal=TERM","--kill-after=5s",str(limit)+"s",
          "/usr/bin/unshare",*flags,"--","/usr/bin/python3","-B","-I",
          str(script),"namespace",mode,str(root),str(uid),str(gid),
          ns_identity("pid"),ns_identity("net"),java]
    env={"PATH":"/usr/bin:/bin","LC_ALL":"C","HOME":str(root)}
    output=root/(mode+".namespace.txt")
    unsettled=False
    with output.open("xb") as out:
        deadline=time.monotonic()+limit+15
        child=subprocess.Popen(args,env=env,stdout=out,stderr=subprocess.STDOUT,start_new_session=True)
        next_storage_check=time.monotonic()+5
        try:
            while True:
                observed=os.waitid(os.P_PID,child.pid,os.WEXITED|os.WNOHANG|os.WNOWAIT)
                if observed is not None: break
                if time.monotonic()>=deadline:
                    unsettled=True
                    break
                if time.monotonic()>=next_storage_check:
                    bounded_private_storage(root,active=True)
                    next_storage_check=time.monotonic()+5
                time.sleep(0.1)
        except BaseException:
            # No further dispatch or observation on uncertainty; let the
            # already armed privileged deadline settle this exact invocation.
            unsettled=True
        try:
            rc=child.wait(timeout=max(0.0,deadline-time.monotonic()))
        except BaseException:
            print("SHELFPULSE_CMAKE3315_OUTER_SETTLEMENT_UNCONFIRMED_HOLD "+mode,flush=True)
            raise RuntimeError("OUTER_SETTLEMENT_UNCONFIRMED_HOLD")
        if unsettled or time.monotonic()>deadline:
            print("SHELFPULSE_CMAKE3315_OUTER_OBSERVATION_HOLD "+mode,flush=True)
            raise RuntimeError("OUTER_OBSERVATION_HOLD")
    need(rc==0)
    bounded_private_storage(root)
    # A clean root timeout wrapper return and a fresh PID namespace's exact
    # child-absence receipt are both necessary. Never infer cleanup from an
    # exit code on failure, and never retry an unconfirmed namespace.
    expected=("SHELFPULSE_CMAKE3315_NAMESPACE_PASS "+mode+"\n"+
              "SHELFPULSE_CMAKE3315_NAMESPACE_CHILDREN_ABSENT_PASS "+mode+"\n").encode()
    need(read(output,4096)==expected)
    with (root/(mode+".settled")).open("xb") as receipt:
        receipt.write(("SHELFPULSE_CMAKE3315_SETTLED "+mode+"\n").encode())
    print("SHELFPULSE_CMAKE3315_OWNED_PHASE_PASS "+mode,flush=True)

def json_at(path):
    return unique_json(read(path,2097152))


def final_fixture(root):
    owned_root(root,os.getuid())
    need(root.parent==Path(os.environ["RUNNER_TEMP"]).resolve(strict=True))
    # Never inspect an in-flight or unverified private project on failure.
    # The primary checkout is guarded separately.
    for mode in ("preflight","dry","configure"):
        log=root/(mode+".namespace.txt")
        settled=root/(mode+".settled")
        if log.exists() or log.is_symlink() or settled.exists() or settled.is_symlink():
            if not (log.exists() and settled.exists() and not log.is_symlink() and not settled.is_symlink()):
                print("SHELFPULSE_CMAKE3315_FINAL_PHASE_UNCONFIRMED_HOLD "+mode,flush=True)
                raise RuntimeError("FINAL_PHASE_UNCONFIRMED_HOLD")
            need(read(settled,256)==("SHELFPULSE_CMAKE3315_SETTLED "+mode+"\n").encode())
            need(read(log,4096)==("SHELFPULSE_CMAKE3315_NAMESPACE_PASS "+mode+"\n"+
                                 "SHELFPULSE_CMAKE3315_NAMESPACE_CHILDREN_ABSENT_PASS "+mode+"\n").encode())
    project=root/"project"
    if not project.exists():
        need(not project.is_symlink())
        print("SHELFPULSE_CMAKE3315_FIXTURE_NOT_CREATED",flush=True)
        return
    check_fixture(root)
    need(not list(project.rglob("lib"+TARGET+".so")) and not list(project.rglob("*.apk")) and
         not list(project.rglob("*.aab")) and not list(project.rglob("*never_build.cpp.o")))
    print("SHELFPULSE_CMAKE3315_FINAL_FIXTURE_SOURCE_NO_TARGET_PASS",flush=True)


def receipt(root):
    owned_root(root,os.getuid())
    need(root.parent==Path(os.environ["RUNNER_TEMP"]).resolve(strict=True))
    check_fixture(root)
    project=root/"project"
    cxx=project/"app/.cxx"
    need(cxx.resolve(strict=True)==cxx)
    caches=list(cxx.glob("Debug/*/*/CMakeCache.txt"))
    need(len(caches)==2 and {p.parent.name for p in caches}==set(ABIS))
    for cache in caches:
        abi=cache.parent.name
        actual={}
        for line in read(cache,2097152).decode("utf-8","strict").splitlines():
            match=re.fullmatch(r"([^/#][^:=]*):([^=]+)=(.*)",line)
            if match:
                name,typ,value=match.groups()
                need(name not in actual)
                actual[name]=value
        for name,value in {"ANDROID_ABI":abi,"ANDROID_PLATFORM":"android-26",
                           "ANDROID_STL":"c++_static","ANDROID_ARM_NEON":"ON",
                           "ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES":"ON",
                           "CMAKE_COMMAND":str(CMAKE/"bin/cmake"),
                           "CMAKE_TOOLCHAIN_FILE":str(NDK/"build/cmake/android.toolchain.cmake"),
                           "CMAKE_GENERATOR":"Ninja",
                           "CMAKE_MAKE_PROGRAM":str(CMAKE/"bin/ninja")}.items():
            need(actual.get(name)==value)
        need(Path(actual["CMAKE_CXX_COMPILER"]).resolve(strict=True).is_relative_to(NDK))
        need("-std=c++17" in actual["CMAKE_CXX_FLAGS"] and "-O3" in actual["CMAKE_CXX_FLAGS"])
        api=cache.parent/".cmake/api/v1"
        query=api/"query/client-agp"
        expected={"codemodel-v2","cache-v2","cmakeFiles-v1"}
        need(set(p.name for p in query.iterdir())==expected and all(read(query/k)==b"" for k in expected))
        reply=api/"reply"
        index=list(reply.glob("index-*.json"))
        need(len(index)==1)
        idx=json_at(index[0]); ver=idx["cmake"]["version"]
        need((ver["major"],ver["minor"],ver["patch"])==(3,31,5) and ver["string"]=="3.31.5")
        need(idx["cmake"]["paths"]["cmake"]==str(CMAKE/"bin/cmake") and
             idx["cmake"]["generator"]["name"]=="Ninja")
        agp=idx["reply"]["client-agp"]
        need(set(agp)==expected)
        def obj(key,kind,major):
            ref=agp[key]
            need(ref["kind"]==kind and ref["version"]["major"]==major)
            name=ref["jsonFile"]
            need(re.fullmatch(r"[A-Za-z0-9_.-]+\.json",name) is not None)
            data=json_at(reply/name)
            need(data["kind"]==kind and data["version"]==ref["version"])
            return data
        cm=obj("codemodel-v2","codemodel",2)
        cached=obj("cache-v2","cache",2); obj("cmakeFiles-v1","cmakeFiles",1)
        entries=cached["entries"]
        lookup={row["name"]:row["value"] for row in entries}
        need(len(lookup)==len(entries))
        for key in ("ANDROID_ABI","ANDROID_PLATFORM","ANDROID_STL","ANDROID_ARM_NEON",
                    "ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES","CMAKE_COMMAND","CMAKE_TOOLCHAIN_FILE",
                    "CMAKE_GENERATOR","CMAKE_MAKE_PROGRAM","CMAKE_CXX_COMPILER","CMAKE_CXX_FLAGS"):
            need(lookup.get(key)==actual[key])
        need(Path(cm["paths"]["source"])==project/"app/src/main/cpp")
        need(Path(cm["paths"]["build"])==cache.parent)
        configs=cm["configurations"]
        need(len(configs)==1 and configs[0]["name"]=="Debug")
        targets=configs[0]["targets"]
        need(len(targets)==1 and targets[0]["name"]==TARGET)
        row=targets[0]
        objname=row["jsonFile"]
        need(re.fullmatch(r"[A-Za-z0-9_.-]+\.json",objname) is not None)
        target=json_at(reply/objname)
        need(target["name"]==TARGET and target["id"]==row["id"] and target["type"]=="SHARED_LIBRARY")
        need([x["path"] for x in target["sources"]]==["never_build.cpp"])
        need(len(target["artifacts"])==1 and Path(target["artifacts"][0]["path"]).name=="lib"+TARGET+".so")
        # AGP's own consumed File API model, not just CMake output.
        agpmodel=json_at(cache.parent/"android_gradle_build.json")
        libs=list(agpmodel["libraries"].values())
        need(len(libs)==1 and libs[0]["artifactName"]==TARGET and libs[0]["abi"]==abi)
        output=Path(libs[0]["output"])
        need(output.is_absolute() and output.name=="lib"+TARGET+".so" and
             output.resolve(strict=False).is_relative_to(project) and
             not output.exists() and not output.is_symlink())
        print("SHELFPULSE_CMAKE3315_ACTUAL_AGP_FILE_API_PASS abi="+abi,flush=True)
    need(not list(project.rglob("lib"+TARGET+".so")) and not list(project.rglob("*.apk")) and not list(project.rglob("*.aab")))
    need(not list(project.rglob("*never_build.cpp.o")))
    print("SHELFPULSE_CMAKE3315_CONFIGURE_ONLY_BOTH_ABI_PASS",flush=True)


if __name__=="__main__":
    try:
        mode=sys.argv[1]
        if mode=="source": source_guard()
        elif mode=="stock": preflight()
        elif mode=="fixture": fixture(Path(sys.argv[2]))
        elif mode in ("preflight","dry","configure"): run_phase(mode,Path(sys.argv[2]))
        elif mode=="receipt": receipt(Path(sys.argv[2]))
        elif mode=="final": final_fixture(Path(sys.argv[2]))
        elif mode=="namespace":
            namespace_child(sys.argv[2],Path(sys.argv[3]),int(sys.argv[4]),int(sys.argv[5]),
                            sys.argv[6],sys.argv[7],sys.argv[8])
        else: raise RuntimeError("UNKNOWN_MODE")
    except BaseException:
        print("SHELFPULSE_CMAKE3315_FIXED_HOLD",flush=True)
        sys.exit(1)
