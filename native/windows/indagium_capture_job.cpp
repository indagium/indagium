#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>

#include <cstdio>
#include <vector>

namespace {
constexpr wchar_t commandVariable[] = L"INDAGIUM_CAPTURE_JOB_COMMAND";
constexpr wchar_t outputVariable[] = L"INDAGIUM_CAPTURE_JOB_OUTPUT";
constexpr int setupFailure = 125;
constexpr DWORD jobPollMs = 50;
// The same quiet time Indagium itself asks of a finished video (FINISH_QUIET_MS in ScriptVideoCapture.kt).
constexpr ULONGLONG outputQuietMs = 1000;

[[noreturn]] void fail(const char* operation) {
    const DWORD error = GetLastError();
    std::fprintf(stderr, "Windows capture launcher: %s failed (error %lu).\n", operation, error);
    std::fflush(stderr);
    ExitProcess(setupFailure);
}

// The launcher already belongs to the job when the child is created. Windows assigns
// descendants to the same job at creation, including a child whose parent immediately exits.
HANDLE createCaptureJob() {
    const HANDLE job = CreateJobObjectW(nullptr, nullptr);
    if (!job) fail("CreateJobObjectW");

    JOBOBJECT_EXTENDED_LIMIT_INFORMATION limits{};
    limits.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
    if (!SetInformationJobObject(job, JobObjectExtendedLimitInformation, &limits, sizeof(limits))) {
        fail("SetInformationJobObject");
    }
    if (!AssignProcessToJobObject(job, GetCurrentProcess())) fail("AssignProcessToJobObject");
    return job;
}

// Reads and removes a variable Indagium passed, so the script never sees it.
std::vector<wchar_t> takeVariable(const wchar_t* name) {
    const DWORD size = GetEnvironmentVariableW(name, nullptr, 0);
    if (size <= 1) fail("GetEnvironmentVariableW");
    std::vector<wchar_t> value(size);
    if (GetEnvironmentVariableW(name, value.data(), size) != size - 1) fail("GetEnvironmentVariableW");
    if (!SetEnvironmentVariableW(name, nullptr)) fail("SetEnvironmentVariableW");
    return value;
}

// Indagium writes to or closes the script's input only at Stop: bytes nobody read, or a closed pipe, mean Stop was asked.
bool stopRequested() {
    DWORD available = 0;
    if (!PeekNamedPipe(GetStdHandle(STD_INPUT_HANDLE), nullptr, 0, nullptr, &available, nullptr)) {
        return GetLastError() == ERROR_BROKEN_PIPE;
    }
    return available > 0;
}

// Tells a process that still writes the video from one that never does (an adb server the script started), which would otherwise
// keep the job, and so Indagium's Stop, waiting.
class OutputWatch {
public:
    explicit OutputWatch(const wchar_t* path) : path_(path) {}

    // Whether the video exists, has not changed for outputQuietMs, and no process holds it open for writing.
    bool finished() {
        LARGE_INTEGER size{};
        FILETIME written{};
        const ULONGLONG now = GetTickCount64();
        if (!readState(size, written)) {
            known_ = false;
            return false;
        }
        if (!known_ || size.QuadPart != size_.QuadPart || CompareFileTime(&written, &written_) != 0) {
            known_ = true;
            size_ = size;
            written_ = written;
            unchangedSince_ = now;
            return false;
        }
        if (size.QuadPart == 0 || now - unchangedSince_ < outputQuietMs) return false;
        // Without FILE_SHARE_WRITE this open fails while any handle can write the file. It is tried only on a quiet file and once per
        // quiet period, as it would in turn refuse a writer that opens the file in that instant.
        const HANDLE unwritten = CreateFileW(path_, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING, 0, nullptr);
        if (unwritten == INVALID_HANDLE_VALUE) {
            unchangedSince_ = now;
            return false;
        }
        CloseHandle(unwritten);
        return true;
    }

private:
    bool readState(LARGE_INTEGER& size, FILETIME& written) const {
        // Asks the file itself: the size in its folder's listing can lag behind while a handle is open.
        const HANDLE file = CreateFileW(
            path_, FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING, 0, nullptr);
        if (file == INVALID_HANDLE_VALUE) return false;
        const bool read = GetFileSizeEx(file, &size) && GetFileTime(file, nullptr, nullptr, &written);
        CloseHandle(file);
        return read;
    }

    const wchar_t* path_;
    bool known_ = false;
    LARGE_INTEGER size_{};
    FILETIME written_{};
    ULONGLONG unchangedSince_ = 0;
};

HANDLE launch(std::vector<wchar_t>& command) {
    HANDLE handles[3]{};
    const DWORD streams[] = {STD_INPUT_HANDLE, STD_OUTPUT_HANDLE, STD_ERROR_HANDLE};
    for (int i = 0; i < 3; ++i) {
        const HANDLE self = GetCurrentProcess();
        if (!DuplicateHandle(self, GetStdHandle(streams[i]), self, &handles[i], 0, TRUE, DUPLICATE_SAME_ACCESS)) {
            fail("DuplicateHandle");
        }
    }

    SIZE_T attributeSize = 0;
    InitializeProcThreadAttributeList(nullptr, 1, 0, &attributeSize);
    std::vector<unsigned char> attributes(attributeSize);
    STARTUPINFOEXW startup{};
    startup.StartupInfo.cb = sizeof(startup);
    startup.StartupInfo.dwFlags = STARTF_USESTDHANDLES;
    startup.StartupInfo.hStdInput = handles[0];
    startup.StartupInfo.hStdOutput = handles[1];
    startup.StartupInfo.hStdError = handles[2];
    startup.lpAttributeList = reinterpret_cast<LPPROC_THREAD_ATTRIBUTE_LIST>(attributes.data());
    if (!InitializeProcThreadAttributeList(startup.lpAttributeList, 1, 0, &attributeSize)) {
        fail("InitializeProcThreadAttributeList");
    }
    if (!UpdateProcThreadAttribute(
            startup.lpAttributeList, 0, PROC_THREAD_ATTRIBUTE_HANDLE_LIST, handles, sizeof(handles), nullptr, nullptr)) {
        fail("UpdateProcThreadAttribute");
    }
    PROCESS_INFORMATION child{};
    if (!CreateProcessW(nullptr, command.data(), nullptr, nullptr, TRUE, EXTENDED_STARTUPINFO_PRESENT | CREATE_NO_WINDOW,
                        nullptr, nullptr, &startup.StartupInfo, &child)) {
        fail("CreateProcessW");
    }
    DeleteProcThreadAttributeList(startup.lpAttributeList);
    for (const HANDLE handle : handles) CloseHandle(handle);
    CloseHandle(child.hThread);
    return child.hProcess;
}
} // namespace

int main() {
    auto command = takeVariable(commandVariable);
    const auto output = takeVariable(outputVariable);
    const HANDLE job = createCaptureJob();
    const HANDLE child = launch(command);

    if (WaitForSingleObject(child, INFINITE) != WAIT_OBJECT_0) fail("WaitForSingleObject");
    DWORD exitCode = 0;
    if (!GetExitCodeProcess(child, &exitCode)) fail("GetExitCodeProcess");
    CloseHandle(child);

    // Keep the launcher, and its sole non-inheritable job handle, alive while an
    // encoder finishes in the background. Killing the launcher closes that handle.
    // After Stop, a process that does not write the video no longer holds it open.
    OutputWatch video(output.data());
    for (;;) {
        JOBOBJECT_BASIC_ACCOUNTING_INFORMATION accounting{};
        if (!QueryInformationJobObject(job, JobObjectBasicAccountingInformation, &accounting, sizeof(accounting), nullptr)) {
            fail("QueryInformationJobObject");
        }
        if (accounting.ActiveProcesses == 1) break;
        if (stopRequested() && video.finished()) break;
        Sleep(jobPollMs);
    }
    // CloseHandle here would kill this process too. ExitProcess preserves the script's status; closing the job with it
    // stops what is left, as Stop does on macOS and Linux.
    ExitProcess(exitCode);
}
