#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>

#include <cerrno>
#include <cstdio>
#include <cstring>
#include <cwchar>
#include <vector>

namespace {
constexpr wchar_t commandVariable[] = L"INDAGIUM_CAPTURE_JOB_COMMAND";
constexpr wchar_t ownerVariable[] = L"INDAGIUM_CAPTURE_JOB_OWNER";
constexpr int setupFailure = 125;
constexpr int ownerExited = 126;
constexpr DWORD jobPollMs = 50;
constexpr ULONGLONG windowsEpochOffsetMs = 11'644'473'600'000ULL;
constexpr ULONGLONG fileTimeTicksPerMs = 10'000ULL;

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

HANDLE openCaptureOwner() {
    const auto identity = takeVariable(ownerVariable);
    wchar_t* separator = nullptr;
    errno = 0;
    const DWORD pid = std::wcstoul(identity.data(), &separator, 10);
    if (errno == ERANGE || pid == 0 || *separator != L':') {
        SetLastError(ERROR_INVALID_DATA);
        fail("Read capture owner PID");
    }
    wchar_t* end = nullptr;
    errno = 0;
    const ULONGLONG expectedStart = std::wcstoull(separator + 1, &end, 10);
    if (errno == ERANGE || expectedStart == 0 || *end != L'\0') {
        SetLastError(ERROR_INVALID_DATA);
        fail("Read capture owner start time");
    }
    const HANDLE owner = OpenProcess(SYNCHRONIZE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE, pid);
    if (!owner) fail("Open capture owner");
    FILETIME creation{}, exit{}, kernel{}, user{};
    if (!GetProcessTimes(owner, &creation, &exit, &kernel, &user)) fail("GetProcessTimes");
    const ULONGLONG startTicks = (static_cast<ULONGLONG>(creation.dwHighDateTime) << 32) | creation.dwLowDateTime;
    // Java's ProcessHandle reports the creation time in Unix epoch milliseconds. A reused PID is not our owner.
    if (startTicks / fileTimeTicksPerMs - windowsEpochOffsetMs != expectedStart) ExitProcess(ownerExited);
    return owner;
}

void exitIfOwnerGone(HANDLE owner, DWORD waitMs) {
    const DWORD result = WaitForSingleObject(owner, waitMs);
    if (result == WAIT_OBJECT_0) ExitProcess(ownerExited);
    if (result != WAIT_TIMEOUT) fail("Wait for capture owner");
}

HANDLE inheritStandardHandle(DWORD stream) {
    const HANDLE self = GetCurrentProcess();
    HANDLE inherited = nullptr;
    if (!DuplicateHandle(self, GetStdHandle(stream), self, &inherited, 0, TRUE, DUPLICATE_SAME_ACCESS)) {
        fail("DuplicateHandle");
    }
    return inherited;
}

HANDLE scriptOutput(bool logCapture) {
    if (logCapture) return inheritStandardHandle(STD_OUTPUT_HANDLE);
    // Video capture reserves stdout for the script's status.
    SECURITY_ATTRIBUTES inheritance{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
    const HANDLE discard = CreateFileW(L"NUL", GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &inheritance, OPEN_EXISTING, 0, nullptr);
    if (discard == INVALID_HANDLE_VALUE) fail("CreateFileW");
    return discard;
}

HANDLE launch(std::vector<wchar_t>& command, bool logCapture) {
    HANDLE handles[] = {inheritStandardHandle(STD_INPUT_HANDLE), scriptOutput(logCapture), inheritStandardHandle(STD_ERROR_HANDLE)};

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

int main(int argc, char** argv) {
    const bool logCapture = argc == 2 && std::strcmp(argv[1], "--log") == 0;
    auto command = takeVariable(commandVariable);
    const HANDLE owner = openCaptureOwner();
    exitIfOwnerGone(owner, 0);
    const HANDLE job = createCaptureJob();
    const HANDLE child = launch(command, logCapture);
    if (logCapture) CloseHandle(GetStdHandle(STD_OUTPUT_HANDLE));

    const HANDLE processes[] = {owner, child};
    const DWORD completed = WaitForMultipleObjects(2, processes, FALSE, INFINITE);
    if (completed == WAIT_OBJECT_0) ExitProcess(ownerExited);
    if (completed != WAIT_OBJECT_0 + 1) fail("Wait for capture owner or script");
    DWORD exitCode = 0;
    if (!GetExitCodeProcess(child, &exitCode)) fail("GetExitCodeProcess");
    CloseHandle(child);
    // The log is the script's stdout. Close the job on exit so a helper cannot hold the pipe open.
    if (logCapture) ExitProcess(exitCode);
    // Tell Indagium the script's status now, then close the pipe: a helper the script left can keep the job running much longer.
    const HANDLE status = GetStdHandle(STD_OUTPUT_HANDLE);
    char text[16];
    const int length = std::snprintf(text, sizeof(text), "%lu\n", exitCode);
    DWORD written = 0;
    if (length > 0) WriteFile(status, text, static_cast<DWORD>(length), &written, nullptr);
    CloseHandle(status);

    // Keep the launcher, and its sole non-inheritable job handle, alive while an
    // background writer finishes. A closed output file does not prove a writer's done.
    // If Stop times out, killing the launcher closes the job and leaves the video unconfirmed.
    for (;;) {
        JOBOBJECT_BASIC_ACCOUNTING_INFORMATION accounting{};
        if (!QueryInformationJobObject(job, JobObjectBasicAccountingInformation, &accounting, sizeof(accounting), nullptr)) {
            fail("QueryInformationJobObject");
        }
        if (accounting.ActiveProcesses == 1) break;
        exitIfOwnerGone(owner, jobPollMs);
    }
    // CloseHandle here would kill the launcher too. ExitProcess preserves the script's status.
    ExitProcess(exitCode);
}
