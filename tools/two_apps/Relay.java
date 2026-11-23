import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Forwards TCP connections: java Relay.java LISTEN_HOST LISTEN_PORT TARGET_HOST TARGET_PORT.
 * Lets a phone on the Wi-Fi reach an emulator's GrabDrop, which only this computer can reach (adb forward).
 */
public class Relay {
    public static void main(String[] a) throws Exception {
        ServerSocket server = new ServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(a[0], Integer.parseInt(a[1])));
        System.out.println("RELAY " + a[0] + ":" + a[1] + " -> " + a[2] + ":" + a[3]);
        System.out.flush();
        int n = 0;
        while (true) {
            Socket client = server.accept();
            n++;
            System.out.println("CONNECTION " + n + " from " + client.getRemoteSocketAddress());
            System.out.flush();
            Socket target;
            try {
                target = new Socket(a[2], Integer.parseInt(a[3]));
            } catch (IOException e) {
                client.close();
                continue;
            }
            pump(client, target);
            pump(target, client);
        }
    }

    static void pump(Socket from, Socket to) {
        Thread t = new Thread(() -> {
            byte[] buf = new byte[65536];
            try {
                InputStream in = from.getInputStream();
                OutputStream out = to.getOutputStream();
                int r;
                while ((r = in.read(buf)) >= 0) {
                    out.write(buf, 0, r);
                    out.flush();
                }
            } catch (IOException ignored) {
                // one side went away
            } finally {
                try { from.close(); } catch (IOException e) { /* already closed */ }
                try { to.close(); } catch (IOException e) { /* already closed */ }
            }
        });
        t.setDaemon(true);
        t.start();
    }
}
