#pragma once

#include <jni.h>

#include <memory>
#include <mutex>
#include <vector>

/**
 * Associates native state with a Kotlin object without a handle field.
 *
 * Entries hold a JNI weak global ref; lookups compare identity with IsSameObject.
 * State whose Kotlin owner has been garbage collected is freed on a periodic sweep.
 * Raw jobject pointers are per-call local refs and must never be used as keys.
 */
template <typename T>
class ObjectRegistry {
public:
    /** Returns the state for obj, creating it on first use. Never null for a non-null obj. */
    T* get(JNIEnv* env, jobject obj) {
        if (!obj) return nullptr;
        std::lock_guard<std::mutex> lock(mu_);
        if (++lookups_ % 64 == 0) sweepLocked(env);
        for (auto& e : entries_) {
            if (env->IsSameObject(e.ref, obj)) return e.value.get();
        }
        Entry e;
        e.ref = env->NewWeakGlobalRef(obj);
        e.value = std::make_unique<T>();
        T* out = e.value.get();
        entries_.push_back(std::move(e));
        return out;
    }

private:
    struct Entry {
        jweak ref = nullptr;
        std::unique_ptr<T> value;
    };

    void sweepLocked(JNIEnv* env) {
        for (size_t i = 0; i < entries_.size();) {
            if (env->IsSameObject(entries_[i].ref, nullptr)) {
                env->DeleteWeakGlobalRef(entries_[i].ref);
                entries_.erase(entries_.begin() + static_cast<long>(i));
            } else {
                ++i;
            }
        }
    }

    std::mutex mu_;
    std::vector<Entry> entries_;
    unsigned lookups_ = 0;
};
