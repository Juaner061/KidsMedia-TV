package org.kidsmediatv.app;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

final class ComputerPairing {
    private static final int PORT = 28091;

    private static Set<InetAddress> broadcastAddresses() throws IOException {
        Set<InetAddress> addresses = new LinkedHashSet<>();
        addresses.add(InetAddress.getByName("255.255.255.255"));
        for (NetworkInterface network : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (!network.isUp() || network.isLoopback()) continue;
            for (InterfaceAddress address : network.getInterfaceAddresses()) {
                if (address.getBroadcast() != null) addresses.add(address.getBroadcast());
            }
        }
        return addresses;
    }

    static String discover() throws IOException {
        byte[] request = "KidsMedia-TV/discover/1".getBytes(StandardCharsets.US_ASCII);
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(900);
            Set<String> hosts = new LinkedHashSet<>();
            for (InetAddress broadcast : broadcastAddresses()) {
                try {
                    socket.send(new DatagramPacket(request, request.length, broadcast, PORT));
                } catch (IOException ignored) {
                    // A VPN or inactive interface may not support broadcast.
                }
            }
            long deadline = android.os.SystemClock.elapsedRealtime() + 1800;
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                DatagramPacket reply = new DatagramPacket(new byte[64], 64);
                try {
                    socket.receive(reply);
                } catch (SocketTimeoutException timeout) {
                    continue;
                }
                String tag = new String(reply.getData(), 0, reply.getLength(), StandardCharsets.US_ASCII);
                if (reply.getPort() != PORT || !"KidsMedia-TV/1".equals(tag)) continue;
                hosts.add(reply.getAddress().getHostAddress());
            }
            if (hosts.size() != 1) throw new IOException("Could not identify a single PC");
            return hosts.iterator().next();
        }
    }

    static JSONObject exchange(String host, String code) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL("http", host, PORT, "/pair").openConnection();
        try {
            connection.setInstanceFollowRedirects(false);
            connection.setConnectTimeout(3500);
            connection.setReadTimeout(5000);
            connection.setRequestMethod("POST");
            connection.setRequestProperty("Content-Type", "application/octet-stream");
            connection.setDoOutput(true);
            connection.setFixedLengthStreamingMode(6);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(code.getBytes(StandardCharsets.US_ASCII));
            }
            if (connection.getResponseCode() == 403) throw new SecurityException();
            if (connection.getResponseCode() != 200) throw new IOException();
            ByteArrayOutputStream data = new ByteArrayOutputStream();
            try (InputStream input = connection.getInputStream()) {
                byte[] block = new byte[1024];
                int size;
                while ((size = input.read(block)) != -1) {
                    if (data.size() + size > 4096) throw new IOException();
                    data.write(block, 0, size);
                }
            }
            JSONObject result = new JSONObject(data.toString("UTF-8"));
            for (String service : new String[]{"media", "brain", "asr"}) {
                JSONObject item = result.getJSONObject(service);
                int port = item.getInt("port");
                if (port < 1 || port > 65535 || !item.getString("token").matches("[A-Za-z0-9_-]{32}"))
                    throw new IOException("Invalid settings");
            }
            return result;
        } finally {
            connection.disconnect();
        }
    }
}
