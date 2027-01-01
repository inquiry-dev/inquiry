#include <inquiry.h>

#include <algorithm>
#include <array>
#include <cstdio>
#include <filesystem>
#include <iomanip>
#include <locale>
#include <memory>
#include <mutex>
#include <sstream>
#include <string>
#include <string_view>
#include <thread>
#include <vector>

#include <fcntl.h>
#ifdef _WIN32
#define NOMINMAX
#include <windows.h>
#include <io.h>
#else
#include <unistd.h>
#endif

namespace {
constexpr size_t max_summary_length = 4096;
constexpr size_t characters_per_line = 78;
constexpr size_t lines_per_page = 44;
std::mutex cache_lock;
std::filesystem::path cache_directory;

// The demo uses PDF's standard Courier font with WinAnsiEncoding.
bool append_win_ansi(std::string &text, unsigned int code) {
    if (code == '\n' || (code >= 0x20 && code <= 0x7e) || (code >= 0xa0 && code <= 0xff)) {
        text += static_cast<char>(code);
        return true;
    }
    constexpr std::array<unsigned int, 32> extended = {
        0x20ac, 0, 0x201a, 0x0192, 0x201e, 0x2026, 0x2020, 0x2021,
        0x02c6, 0x2030, 0x0160, 0x2039, 0x0152, 0, 0x017d, 0,
        0, 0x2018, 0x2019, 0x201c, 0x201d, 0x2022, 0x2013, 0x2014,
        0x02dc, 0x2122, 0x0161, 0x203a, 0x0153, 0, 0x017e, 0x0178,
    };
    if (code == 0) return false;
    const auto match = std::find(extended.begin(), extended.end(), code);
    if (match == extended.end()) return false;
    text += static_cast<char>(0x80 + (match - extended.begin()));
    return true;
}

int hex_digit(char ch) {
    if (ch >= '0' && ch <= '9') return ch - '0';
    if (ch >= 'a' && ch <= 'f') return ch - 'a' + 10;
    if (ch >= 'A' && ch <= 'F') return ch - 'A' + 10;
    return -1;
}

// The bridge serializes the argument object compactly. Accept its one required string field.
bool decode_summary(std::string_view json, std::string &summary) {
    constexpr std::string_view prefix = "{\"summary\":\"";
    if (json.substr(0, prefix.size()) != prefix || json.size() <= prefix.size() + 2 ||
        json.substr(json.size() - 2) != "\"}") return false;
    json = json.substr(prefix.size(), json.size() - prefix.size() - 2);
    if (json.size() > max_summary_length * 6) return false;
    for (size_t i = 0; i < json.size();) {
        unsigned int code = static_cast<unsigned char>(json[i++]);
        if (code == '"' || code < 0x20) return false;
        if (code == '\\') {
            if (i == json.size()) return false;
            code = static_cast<unsigned char>(json[i++]);
            if (code == 'n') {
                code = '\n';
            } else if (code == 'u') {
                code = 0;
                if (json.size() - i < 4) return false;
                for (int j = 0; j < 4; ++j) {
                    const int digit = hex_digit(json[i++]);
                    if (digit < 0) return false;
                    code = (code << 4) | static_cast<unsigned int>(digit);
                }
            } else if (code != '"' && code != '\\' && code != '/') {
                return false;
            }
        } else if (code >= 0x80) {
            const int continuation = code >= 0xe0 ? 2 : 1;
            if (code < 0xc2 || code >= 0xf0 || json.size() - i < continuation) return false;
            code &= continuation == 2 ? 0x0f : 0x1f;
            for (int j = 0; j < continuation; ++j) {
                const unsigned int part = static_cast<unsigned char>(json[i++]);
                if ((part & 0xc0) != 0x80) return false;
                code = (code << 6) | (part & 0x3f);
            }
            if (continuation == 2 && code < 0x800) return false;
        }
        if (!append_win_ansi(summary, code) || summary.size() > max_summary_length) return false;
    }
    return summary.find_first_not_of(" \n") != std::string::npos;
}

std::vector<std::string> wrap(const std::string &text) {
    std::vector<std::string> lines;
    std::istringstream input(text);
    std::string line;
    while (std::getline(input, line)) {
        while (line.size() > characters_per_line) {
            const auto space = line.rfind(' ', characters_per_line);
            const bool split_at_space = space != std::string::npos && space > 0;
            const size_t end = split_at_space ? space : characters_per_line;
            lines.push_back(line.substr(0, end));
            line.erase(0, end + (split_at_space ? 1 : 0));
        }
        lines.push_back(line);
    }
    return lines;
}

void show_line(std::ostream &stream, const std::string &text) {
    stream << '(';
    for (const char ch : text) {
        if (ch == '(' || ch == ')' || ch == '\\') stream << '\\';
        stream << ch;
    }
    stream << ") Tj\n";
}

std::string make_pdf(inquiry_call call, const std::string &summary) {
    const auto lines = wrap(summary);
    const auto pages = (lines.size() + lines_per_page - 1) / lines_per_page;
    std::ostringstream pdf;
    pdf.imbue(std::locale::classic());
    pdf << "%PDF-1.4\n%\xe2\xe3\xcf\xd3\n";
    std::vector<std::streamoff> offsets{0};
    const auto begin_object = [&] {
        offsets.push_back(pdf.tellp());
        pdf << offsets.size() - 1 << " 0 obj\n";
    };
    begin_object();
    pdf << "<< /Type /Catalog /Pages 2 0 R >>\nendobj\n";
    begin_object();
    pdf << "<< /Type /Pages /Count " << pages << " /Kids [";
    for (size_t page = 0; page < pages; ++page) pdf << 4 + page * 2 << " 0 R ";
    pdf << "] >>\nendobj\n";
    begin_object();
    pdf << "<< /Type /Font /Subtype /Type1 /BaseFont /Courier /Encoding /WinAnsiEncoding >>\nendobj\n";

    for (size_t page = 0; page < pages; ++page) {
        if (inquiry_call_is_cancelled(call)) return {};
        begin_object();
        pdf << "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
            << "/Resources << /Font << /F1 3 0 R >> >> /Contents " << 5 + page * 2 << " 0 R >>\nendobj\n";
        std::ostringstream content;
        content << "BT\n/F1 18 Tf\n48 738 Td\n";
        show_line(content, "Weekly meeting summary");
        content << "/F1 11 Tf\n15 TL\n0 -32 Td\n";
        const size_t end = std::min(lines.size(), (page + 1) * lines_per_page);
        for (size_t line = page * lines_per_page; line < end; ++line) {
            show_line(content, lines[line]);
            content << "T*\n";
        }
        content << "ET\n";
        const std::string stream = content.str();
        begin_object();
        pdf << "<< /Length " << stream.size() << " >>\nstream\n" << stream << "endstream\nendobj\n";
    }
    const auto xref = pdf.tellp();
    pdf << "xref\n0 " << offsets.size() << "\n0000000000 65535 f \n";
    for (size_t object = 1; object < offsets.size(); ++object) {
        pdf << std::setw(10) << std::setfill('0') << offsets[object] << " 00000 n \n";
    }
    pdf << "trailer\n<< /Size " << offsets.size() << " /Root 1 0 R >>\nstartxref\n" << xref << "\n%%EOF\n";
    return pdf.str();
}

using TempFile = std::unique_ptr<FILE, decltype(&std::fclose)>;

TempFile open_temporary(const std::filesystem::path &directory) {
#ifdef _WIN32
    wchar_t path[MAX_PATH];
    if (!GetTempFileNameW(directory.c_str(), L"iqp", 0, path)) return {nullptr, std::fclose};
    const int fd = _wopen(path, _O_RDWR | _O_BINARY | _O_TEMPORARY | _O_NOINHERIT);
    if (fd < 0) DeleteFileW(path);
    FILE *file = fd < 0 ? nullptr : _fdopen(fd, "w+b");
    if (!file && fd >= 0) _close(fd);
#else
    std::string path = (directory / "inquiry-weekly-XXXXXX").native();
    const int fd = mkstemp(path.data());
    if (fd < 0) return {nullptr, std::fclose};
    if (unlink(path.c_str()) != 0 || fcntl(fd, F_SETFD, FD_CLOEXEC) != 0) {
        close(fd);
        return {nullptr, std::fclose};
    }
    FILE *file = fdopen(fd, "w+b");
    if (!file) close(fd);
#endif
    return TempFile(file, std::fclose);
}

void create_weekly_pdf(inquiry_call call, const std::string &arguments, const std::filesystem::path &directory) {
    try {
        std::string summary;
        if (!decode_summary(arguments, summary)) {
            inquiry_tool_fail(call, "Enter a nonblank summary of at most 4096 characters using Western European text.");
            return;
        }
        if (inquiry_call_is_cancelled(call)) return;
        const std::string pdf = make_pdf(call, summary);
        if (pdf.empty() || inquiry_call_is_cancelled(call)) return;
        auto file = open_temporary(directory);
        if (!file || std::fwrite(pdf.data(), 1, pdf.size(), file.get()) != pdf.size() ||
            std::fflush(file.get()) != 0 || std::fseek(file.get(), 0, SEEK_SET) != 0) {
            inquiry_tool_fail(call, "Could not write the weekly PDF.");
            return;
        }
        char id[INQUIRY_FILE_ID_CAPACITY];
#ifdef _WIN32
        const int source = _fileno(file.get());
#else
        const int source = fileno(file.get());
#endif
        if (!inquiry_file_import_fd(call, source, "weekly-meetings.pdf", "application/pdf", id)) {
            inquiry_tool_fail(call, "Could not save the weekly PDF.");
            return;
        }
        const std::string result = std::string("{\"id\":\"") + id +
            "\",\"name\":\"weekly-meetings.pdf\",\"mimeType\":\"application/pdf\",\"sizeBytes\":" +
            std::to_string(pdf.size()) + "}";
        inquiry_tool_complete(call, result.c_str());
    } catch (...) {
        inquiry_tool_fail(call, "Could not create the weekly PDF.");
    }
}

void invoke(inquiry_call call, const char *arguments, void *) {
    try {
        std::filesystem::path directory;
        {
            std::lock_guard<std::mutex> lock(cache_lock);
            directory = cache_directory;
        }
        std::thread(create_weekly_pdf, call, std::string(arguments), std::move(directory)).detach();
    } catch (...) {
        inquiry_tool_fail(call, "Could not start the weekly PDF worker.");
    }
}
}

extern "C" JNIEXPORT jboolean JNICALL Java_io_github_inquirydev_host_PdfDemo_register(
    JNIEnv *env, jobject, jobject registry, jstring cache) {
    const char *path = env->GetStringUTFChars(cache, nullptr);
    if (!path) return JNI_FALSE;
    try {
        std::lock_guard<std::mutex> lock(cache_lock);
        cache_directory = std::filesystem::u8path(path);
    } catch (...) {
        env->ReleaseStringUTFChars(cache, path);
        return JNI_FALSE;
    }
    env->ReleaseStringUTFChars(cache, path);
    const inquiry_tool tool = {
        "weekly_pdf", "Create a weekly meeting PDF from an existing summary",
        R"({"type":"object","properties":{"summary":{"type":"string","minLength":1,"maxLength":4096}},"required":["summary"],"additionalProperties":false})",
        nullptr, nullptr, INQUIRY_APPROVAL_ONCE, 0, invoke, nullptr,
    };
    return inquiry_tool_register(env, registry, &tool);
}
