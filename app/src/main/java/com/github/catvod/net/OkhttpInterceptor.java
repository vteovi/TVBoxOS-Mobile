package com.github.catvod.net;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.github.tvbox.osc.util.HawkConfig;
import com.google.common.net.HttpHeaders;
import com.orhanobut.hawk.Hawk;

import java.io.IOException;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.BufferedSource;
import okio.Okio;

public class OkhttpInterceptor implements Interceptor {

    @NonNull
    @Override
    public Response intercept(@NonNull Chain chain) throws IOException {
        // 爬虫 jar 自己发的请求也走这里：用户配了接口 UA 且请求没自带 UA 时补上，
        // 这样设置里换 UA 才能真正影响「取片单/取详情」这一步（服务端白名单多半查这里）。
        Request request = chain.request();
        String customUa = customUserAgent();
        if (customUa != null && request.header("User-Agent") == null) {
            request = request.newBuilder().header("User-Agent", customUa).build();
        }
        Response response = chain.proceed(request);
        String encoding = response.header(HttpHeaders.CONTENT_ENCODING);
        if (response.body() == null || encoding == null || !encoding.equals("deflate")) return response;
        InflaterInputStream is = new InflaterInputStream(response.body().byteStream(), new Inflater(true));
        return response.newBuilder().headers(response.headers()).body(new ResponseBody() {
            @Nullable
            @Override
            public MediaType contentType() {
                return response.body().contentType();
            }

            @Override
            public long contentLength() {
                return response.body().contentLength();
            }

            @NonNull
            @Override
            public BufferedSource source() {
                return Okio.buffer(Okio.source(is));
            }
        }).build();
    }

    /** 设置里的接口 UA；空表示不干预，保持 OkHttp 自带的 okhttp/x.y.z。 */
    private static String customUserAgent() {
        try {
            String ua = Hawk.get(HawkConfig.API_UA, "");
            if (ua != null) {
                ua = ua.trim();
                if (ua.length() > 0) return ua;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }
}
