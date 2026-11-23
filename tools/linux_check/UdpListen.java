import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;

/** Prints every GrabDrop beacon heard on a UDP port for a while: "BEACON <name> from <address>". */
public class UdpListen {
    public static void main(String[] args) throws Exception {
        int port = Integer.parseInt(args[0]);
        long until = System.currentTimeMillis() + Long.parseLong(args[1]) * 1000;
        DatagramSocket s = new DatagramSocket(null);
        s.setReuseAddress(true);
        s.setBroadcast(true);
        s.bind(new InetSocketAddress(port));
        s.setSoTimeout(500);
        System.out.println("LISTENING " + port);
        System.out.flush();
        byte[] buf = new byte[2048];
        while (System.currentTimeMillis() < until) {
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                s.receive(p);
            } catch (SocketTimeoutException e) {
                continue;
            }
            if (p.getLength() >= 16 && buf[0] == 'G' && buf[1] == 'D' && buf[2] == 'B' && buf[3] == '1') {
                int n = buf[15] & 0xff;
                String name = new String(buf, 16, Math.min(n, p.getLength() - 16), StandardCharsets.UTF_8);
                System.out.println("BEACON " + name + " from " + p.getAddress().getHostAddress());
                System.out.flush();
            }
        }
        System.out.println("DONE");
    }
}
