#include <jni.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <deque>
#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

namespace {
struct Quote {
    double bid;
    double ask;
    jlong timestamp_ms;
};
std::mutex quote_mutex;
std::unordered_map<std::string, Quote> quote_cache;
constexpr std::size_t MAX_CACHED_QUOTES = 128;

std::string to_string(JNIEnv* env, jstring value) {
    if (value == nullptr) return {};
    const char* chars = env->GetStringUTFChars(value, nullptr);
    if (chars == nullptr) return {};
    std::string output(chars);
    env->ReleaseStringUTFChars(value, chars);
    return output;
}

bool valid_series(JNIEnv* env, jdoubleArray highs_array, jdoubleArray lows_array,
                  jdoubleArray closes_array, std::vector<double>& highs,
                  std::vector<double>& lows, std::vector<double>& closes) {
    if (!highs_array || !lows_array || !closes_array) return false;
    const jsize size = env->GetArrayLength(closes_array);
    if (size < 15 || size > 5000 || env->GetArrayLength(highs_array) != size ||
        env->GetArrayLength(lows_array) != size) return false;
    highs.resize(static_cast<std::size_t>(size));
    lows.resize(static_cast<std::size_t>(size));
    closes.resize(static_cast<std::size_t>(size));
    env->GetDoubleArrayRegion(highs_array, 0, size, highs.data());
    env->GetDoubleArrayRegion(lows_array, 0, size, lows.data());
    env->GetDoubleArrayRegion(closes_array, 0, size, closes.data());
    if (env->ExceptionCheck()) return false;
    for (jsize i = 0; i < size; ++i) {
        const double h = highs[static_cast<std::size_t>(i)];
        const double l = lows[static_cast<std::size_t>(i)];
        const double c = closes[static_cast<std::size_t>(i)];
        if (!std::isfinite(h) || !std::isfinite(l) || !std::isfinite(c) ||
            h <= 0.0 || l <= 0.0 || c <= 0.0 || h < l) return false;
    }
    return true;
}

double ema(const std::vector<double>& values, int period) {
    if (values.size() < static_cast<std::size_t>(period)) return NAN;
    double current = 0.0;
    for (int i = 0; i < period; ++i) current += values[static_cast<std::size_t>(i)];
    current /= period;
    const double alpha = 2.0 / (period + 1.0);
    for (std::size_t i = static_cast<std::size_t>(period); i < values.size(); ++i) {
        current = alpha * values[i] + (1.0 - alpha) * current;
    }
    return current;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_example_data_market_NativeMarketCore_cacheQuoteNative(
    JNIEnv* env, jobject, jstring symbol_value, jdouble bid, jdouble ask, jlong timestamp_ms) {
    const std::string symbol = to_string(env, symbol_value);
    if (symbol.empty() || symbol.size() > 32 || !std::isfinite(bid) || !std::isfinite(ask) ||
        bid <= 0.0 || ask < bid || timestamp_ms <= 0) return JNI_FALSE;
    std::lock_guard<std::mutex> guard(quote_mutex);
    auto found = quote_cache.find(symbol);
    if (found != quote_cache.end() && timestamp_ms < found->second.timestamp_ms) return JNI_FALSE;
    if (found == quote_cache.end() && quote_cache.size() >= MAX_CACHED_QUOTES) {
        auto oldest = std::min_element(quote_cache.begin(), quote_cache.end(),
            [](const auto& left, const auto& right) {
                return left.second.timestamp_ms < right.second.timestamp_ms;
            });
        if (oldest != quote_cache.end()) quote_cache.erase(oldest);
    }
    quote_cache[symbol] = Quote{bid, ask, timestamp_ms};
    return JNI_TRUE;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_example_data_market_NativeMarketCore_cachedQuoteNative(
    JNIEnv* env, jobject, jstring symbol_value) {
    const std::string symbol = to_string(env, symbol_value);
    std::lock_guard<std::mutex> guard(quote_mutex);
    const auto found = quote_cache.find(symbol);
    if (found == quote_cache.end()) return nullptr;
    const jdouble values[3] = {
        found->second.bid, found->second.ask,
        static_cast<jdouble>(found->second.timestamp_ms)
    };
    jdoubleArray result = env->NewDoubleArray(3);
    if (result != nullptr) env->SetDoubleArrayRegion(result, 0, 3, values);
    return result;
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_com_example_data_market_NativeMarketCore_fastFeaturesNative(
    JNIEnv* env, jobject, jdoubleArray highs_array, jdoubleArray lows_array,
    jdoubleArray closes_array) {
    std::vector<double> highs, lows, closes;
    if (!valid_series(env, highs_array, lows_array, closes_array, highs, lows, closes)) return nullptr;

    const double ema20 = ema(closes, 20);
    double rsi14 = NAN;
    if (closes.size() > 14) {
        double gains = 0.0, losses = 0.0;
        const std::size_t start = closes.size() - 14;
        for (std::size_t i = start; i < closes.size(); ++i) {
            const double change = closes[i] - closes[i - 1];
            if (change > 0.0) gains += change;
            else losses -= change;
        }
        gains /= 14.0;
        losses /= 14.0;
        rsi14 = losses == 0.0 ? (gains > 0.0 ? 100.0 : 50.0)
                             : 100.0 - (100.0 / (1.0 + gains / losses));
    }

    double atr14 = NAN;
    if (closes.size() > 14) {
        double true_range_sum = 0.0;
        const std::size_t start = closes.size() - 14;
        for (std::size_t i = start; i < closes.size(); ++i) {
            const double high_low = highs[i] - lows[i];
            const double high_prev = std::abs(highs[i] - closes[i - 1]);
            const double low_prev = std::abs(lows[i] - closes[i - 1]);
            true_range_sum += std::max({high_low, high_prev, low_prev});
        }
        atr14 = true_range_sum / 14.0;
    }
    const jdouble values[3] = {ema20, rsi14, atr14};
    jdoubleArray result = env->NewDoubleArray(3);
    if (result != nullptr) env->SetDoubleArrayRegion(result, 0, 3, values);
    return result;
}
