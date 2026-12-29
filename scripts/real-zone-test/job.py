"""Launch two fixture JVMs in the same private desktop and Windows job."""
from contextlib import contextmanager, ExitStack
import ctypes
from ctypes import wintypes
import os
from pathlib import Path
import subprocess
import time

from desktop import PrivateDesktop
from audio import guard as guard_audio


class JobBasicLimits(ctypes.Structure):
    _fields_ = [('process_time', ctypes.c_int64), ('job_time', ctypes.c_int64),
                ('limit_flags', wintypes.DWORD), ('minimum_working_set', ctypes.c_size_t),
                ('maximum_working_set', ctypes.c_size_t), ('active_process_limit', wintypes.DWORD),
                ('affinity', ctypes.c_size_t), ('priority_class', wintypes.DWORD),
                ('scheduling_class', wintypes.DWORD)]


class JobExtendedLimits(ctypes.Structure):
    _fields_ = [('basic', JobBasicLimits), ('io_counters', ctypes.c_uint64 * 6),
                ('process_memory_limit', ctypes.c_size_t), ('job_memory_limit', ctypes.c_size_t),
                ('peak_process_memory', ctypes.c_size_t), ('peak_job_memory', ctypes.c_size_t)]


class JobAccounting(ctypes.Structure):
    _fields_ = [('times', ctypes.c_int64 * 4), ('page_faults', wintypes.DWORD),
                ('total_processes', wintypes.DWORD), ('active_processes', wintypes.DWORD),
                ('terminated_processes', wintypes.DWORD)]


class StartupInfo(ctypes.Structure):
    _fields_ = [('cb', wintypes.DWORD), ('reserved', wintypes.LPWSTR), ('desktop', wintypes.LPWSTR),
                ('title', wintypes.LPWSTR), ('position_size_counts', wintypes.DWORD * 7),
                ('flags', wintypes.DWORD), ('show', wintypes.WORD), ('reserved_size', wintypes.WORD),
                ('reserved_buffer', ctypes.c_void_p), ('stdin', wintypes.HANDLE),
                ('stdout', wintypes.HANDLE), ('stderr', wintypes.HANDLE)]


class ProcessInfo(ctypes.Structure):
    _fields_ = [('process', wintypes.HANDLE), ('thread', wintypes.HANDLE),
                ('pid', wintypes.DWORD), ('thread_id', wintypes.DWORD)]


class SourceProcess:
    def __init__(self, handle, pid):
        self.handle = handle
        self.pid = pid

    def poll(self):
        import _winapi
        if _winapi.WaitForSingleObject(self.handle, 0) == _winapi.WAIT_TIMEOUT:
            return None
        return _winapi.GetExitCodeProcess(self.handle)


class GameJob:
    def __init__(self, processes, active, check):
        self.processes = processes
        self.active = active
        self.check = check


@contextmanager
def game_job(launches, env, lifecycle):
    """Start the two fixture JVMs inside the same private desktop and Windows job."""
    import _winapi
    import msvcrt

    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    handle, dword, pointer = wintypes.HANDLE, wintypes.DWORD, ctypes.c_void_p
    functions = (
        ('CreateJobObjectW', handle, [pointer, wintypes.LPCWSTR]),
        ('SetInformationJobObject', wintypes.BOOL, [handle, ctypes.c_int, pointer, dword]),
        ('AssignProcessToJobObject', wintypes.BOOL, [handle, handle]),
        ('QueryInformationJobObject', wintypes.BOOL, [handle, ctypes.c_int, pointer, dword, pointer]),
        ('TerminateJobObject', wintypes.BOOL, [handle, wintypes.UINT]),
        ('ResumeThread', dword, [handle]),
        ('CreateProcessW', wintypes.BOOL, [wintypes.LPCWSTR, wintypes.LPWSTR, pointer, pointer,
                                           wintypes.BOOL, dword, pointer, wintypes.LPCWSTR,
                                           ctypes.POINTER(StartupInfo), ctypes.POINTER(ProcessInfo)]),
    )
    for name, result, arguments in functions:
        fn = getattr(kernel, name)
        fn.restype, fn.argtypes = result, arguments

    def checked(result):
        if not result:
            raise ctypes.WinError(ctypes.get_last_error())
        return result

    def query_job(info_class, buffer, size):
        return kernel.QueryInformationJobObject(job, info_class, buffer, size, None)

    def active_count():
        accounting = JobAccounting()
        checked(query_job(1, ctypes.byref(accounting), ctypes.sizeof(accounting)))
        return accounting.active_processes

    def members():
        capacity = max(4, active_count())
        while True:
            class ProcessIds(ctypes.Structure):
                _fields_ = [('assigned', dword), ('returned', dword), ('pids', ctypes.c_size_t * capacity)]

            ids = ProcessIds()
            if query_job(3, ctypes.byref(ids), ctypes.sizeof(ids)):  # JobObjectBasicProcessIdList
                return set(ids.pids[:ids.returned])
            if ctypes.get_last_error() != 234 or capacity >= 1024:  # ERROR_MORE_DATA
                raise ctypes.WinError(ctypes.get_last_error())
            capacity *= 2

    def abort_job():
        checked(kernel.TerminateJobObject(job, 1))

    def stop_job():
        deadline = time.monotonic() + 20
        if active_count():
            checked(kernel.TerminateJobObject(job, 1))
        # Accounting can reach zero while a terminated process is still
        # releasing its window and stdout handles.
        for process in processes:
            remaining_ms = max(0, int((deadline - time.monotonic()) * 1000))
            if _winapi.WaitForSingleObject(process.handle, remaining_ms) == _winapi.WAIT_TIMEOUT:
                raise TimeoutError(f"等待夹具进程退出超时（PID {process.pid}）")
        while active_count():
            if time.monotonic() >= deadline:
                raise TimeoutError("等待夹具 Job 进程树退出超时")
            time.sleep(0.05)
        lifecycle["processesAfterCleanup"] = active_count()
        lifecycle["exitCodesAfterCleanup"] = [process.poll() for process in processes]

    with ExitStack() as stack:
        job = checked(kernel.CreateJobObjectW(None, None))
        stack.callback(_winapi.CloseHandle, job)
        limits = JobExtendedLimits()
        limits.basic.limit_flags = 0x2000  # JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE
        checked(kernel.SetInformationJobObject(job, 9, ctypes.byref(limits), ctypes.sizeof(limits)))

        process_handles = stack.enter_context(ExitStack())
        processes = []
        threads = []
        desktop = PrivateDesktop()

        def close_desktop():
            desktop.close()
            lifecycle["inputDesktopAfterCleanup"] = desktop.input_desktop_after_close
            lifecycle["desktopHandlesClosed"] = True

        stack.callback(close_desktop)
        # Stop the job before closing the desktop, even if a later launch fails.
        stack.callback(stop_job)
        desktop.start(members, abort_job)
        lifecycle["audio"] = {}
        desktop.start_worker("audio", guard_audio, desktop.stopping, members, lifecycle["audio"])
        lifecycle.update(name=desktop.name, workDesktop=desktop.home_name,
                         trayReady=True, returnReady=True, mouseGuardReady=True)

        # Route only the two isolated JVMs to OpenAL Soft's silent output. This
        # applies before Minecraft initializes sound, including on device reload.
        env = {k: v for k, v in env.items() if k.upper() != "ALSOFT_DRIVERS"}
        env["ALSOFT_DRIVERS"] = "null"
        lifecycle["openalDrivers"] = env["ALSOFT_DRIVERS"]
        block = '\0'.join(f'{k}={v}' for k, v in sorted(env.items(), key=lambda item: item[0].upper()))
        environment = ctypes.create_unicode_buffer(block + '\0')
        for argv, cwd, log in launches:
            output = stack.enter_context(Path(log).open('wb'))
            null = stack.enter_context(open(os.devnull, 'rb'))
            stdin, stdout = (msvcrt.get_osfhandle(file.fileno()) for file in (null, output))
            startup = StartupInfo()
            startup.cb = ctypes.sizeof(startup)
            startup.desktop = desktop.name
            startup.flags = subprocess.STARTF_USESTDHANDLES
            startup.stdin, startup.stdout, startup.stderr = stdin, stdout, stdout
            info = ProcessInfo()
            with ExitStack() as inherit:
                for fd in (stdin, stdout):
                    os.set_handle_inheritable(fd, True)
                    inherit.callback(os.set_handle_inheritable, fd, False)
                flags = 0x4 | 0x400 | subprocess.CREATE_NO_WINDOW  # SUSPENDED | UNICODE_ENVIRONMENT
                checked(kernel.CreateProcessW(argv[0], ctypes.create_unicode_buffer(subprocess.list2cmdline(argv)),
                                              None, None, True, flags, environment, str(cwd),
                                              ctypes.byref(startup), ctypes.byref(info)))
                process_handles.callback(_winapi.CloseHandle, info.process)
                process_handles.callback(_winapi.CloseHandle, info.thread)
                try:
                    checked(kernel.AssignProcessToJobObject(job, info.process))
                except BaseException:
                    _winapi.TerminateProcess(info.process, 1)
                    if _winapi.WaitForSingleObject(info.process, 5000) == _winapi.WAIT_TIMEOUT:
                        raise TimeoutError("等待未加入 Job 的挂起进程退出超时")
                    raise
                processes.append(SourceProcess(info.process, info.pid))
                threads.append(info.thread)

        desktop.check()
        lifecycle["guardedProcessIds"] = sorted(members())
        for thread in threads:
            if kernel.ResumeThread(thread) == 0xffffffff:
                raise ctypes.WinError(ctypes.get_last_error())
        yield GameJob(processes, active_count, desktop.check)
