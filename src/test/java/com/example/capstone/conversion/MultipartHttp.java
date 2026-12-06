package com.example.capstone.conversion;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Flow;
import java.nio.ByteBuffer;

/** 실제 서블릿 스택(임의 포트의 Tomcat)으로 multipart를 보내는 시험 도구. MockMvc는 multipart 한도를 거치지 않는다. */
final class MultipartHttp {
    static final String BOUNDARY="capstone-test-boundary";
    private static final HttpClient client=HttpClient.newHttpClient();
    private MultipartHttp() { }

    /** 파일 부분 하나인 multipart 본문. */
    static byte[] body(byte[] file,String type) throws Exception {
        var out=new ByteArrayOutputStream(file.length+512);
        out.write(("--"+BOUNDARY+"\r\nContent-Disposition: form-data; name=\"file\"; filename=\"source\"\r\nContent-Type: "+type+"\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(file);
        out.write(("\r\n--"+BOUNDARY+"--\r\n").getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    static HttpResponse<String> post(int port,String path,byte[] body,String token) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Content-Type","multipart/form-data; boundary="+BOUNDARY)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if(token!=null)request.header("Authorization","Bearer "+token);
        return client.send(request.build(),HttpResponse.BodyHandlers.ofString());
    }

    /** 길이를 알리지 않는(chunked) 본문으로 보낸다. */
    static HttpResponse<String> postChunked(int port,String path,byte[] body,String token) throws Exception {
        var known=HttpRequest.BodyPublishers.ofByteArray(body);
        HttpRequest.BodyPublisher unknown=new HttpRequest.BodyPublisher() {
            @Override public long contentLength() { return -1; }
            @Override public void subscribe(Flow.Subscriber<? super ByteBuffer> subscriber) { known.subscribe(subscriber); }
        };
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Content-Type","multipart/form-data; boundary="+BOUNDARY)
                .header("Authorization","Bearer "+token).POST(unknown).build(),HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<byte[]> get(int port,String path,String token) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create("http://localhost:"+port+path)).header("Authorization","Bearer "+token).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray());
    }
}
