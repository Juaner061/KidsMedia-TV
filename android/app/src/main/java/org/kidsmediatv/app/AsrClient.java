package org.kidsmediatv.app;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;

/** 最小 HTTP PCM 上传客户端（HttpURLConnection，无第三方依赖） */
class AsrClient {

    static String postPcm(String urlStr, byte[] body, int timeoutMs) throws Exception {
        HttpURLConnection c = BackendConfig.open(urlStr);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setConnectTimeout(3000);
        c.setReadTimeout(timeoutMs);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        c.setRequestProperty("Content-Length", String.valueOf(body.length));
        c.getOutputStream().write(body);
        c.getOutputStream().flush();
        int code = c.getResponseCode();
        InputStream is = code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close();
        c.disconnect();
        return "HTTP" + code + " " + bos.toString("UTF-8");
    }
}
