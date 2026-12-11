#pragma once

#include <initializer_list>
#include <string>
#include <vector>

/* Owning argv builder for the vendored ctrtool/makerom entry points:
 * holds the argument strings and hands out a null-terminated
 * char** over them, with size() as the argc (the terminator is not
 * counted). Shared by cia3ds_jni.cpp and twl_cia.cpp so both callers
 * build argv the same way. Kept out of jni_util.h on purpose: this
 * helper is JNI-free, and twl_cia.cpp is also compiled by the host
 * test driver, which has no JNI or Android headers. */
class Argv {
public:
    explicit Argv(std::initializer_list<std::string> list) : owned_(list) {
        rebuild();
    }

    void push(const std::string &s) {
        owned_.push_back(s);
        rebuild();
    }

    int size() const { return (int)owned_.size(); }
    char **data() { return ptrs_.data(); }

private:
    void rebuild() {
        ptrs_.clear();
        ptrs_.reserve(owned_.size() + 1);
        for (auto &s : owned_) {
            ptrs_.push_back(const_cast<char *>(s.c_str()));
        }
        ptrs_.push_back(nullptr);
    }

    std::vector<std::string> owned_;
    std::vector<char *> ptrs_;
};
