#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0A00
#endif
#include <windows.h>

#include <cstdio>
#include <vector>

namespace {
constexpr wchar_t commandVariable[] = L"INDAGIUM_CAPTURE_JOB_COMMAND";
constexpr int setupFailure = 125;
constexpr DWORD jobPollMs = 50;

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

HANDLE inheritStandardHandle(DWORD stream) {
    const HANDLE self = GetCurrentProcess();
    HANDLE inherited = nullptr;
    if (!DuplicateHandle(self, GetStdHandle(stream), self, &inherited, 0, TRUE, DUPLICATE_SAME_ACCESS)) {
        fail("DuplicateHandle");
    }
    return inherited;
}

HANDLE launch(std::vector<wchar_t>& command) {
    // The launcher holds stdout open until the script exits. The script's own output is discarded.
    SECURITY_ATTRIBUTES inheritance{sizeof(SECURITY_ATTRIBUTES), nullptr, TRUE};
    const HANDLE discard = CreateFileW(L"NUL", GENERIC_WRITE, FILE_SHARE_READ | FILE_SHARE_WRITE, &inheritance, OPEN_EXISTING, 0, nullptr);
    if (discard == INVALID_HANDLE_VALUE) fail("CreateFileW");
    HANDLE handles[] = {inheritStandardHandle(STD_INPUT_HANDLE), discard, inheritStandardHandle(STD_ERROR_HANDLE)};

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
    const HANDLE job = createCaptureJob();
    const HANDLE child = launch(command);

    if (WaitForSingleObject(child, INFINITE) != WAIT_OBJECT_0) fail("WaitForSingleObject");
    DWORD exitCode = 0;
    if (!GetExitCodeProcess(child, &exitCode)) fail("GetExitCodeProcess");
    CloseHandle(child);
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
        Sleep(jobPollMs);
    }
    // CloseHandle here would kill the launcher too. ExitProcess preserves the script's status.
    ExitProcess(exitCode);
}
