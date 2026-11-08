import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import javax.swing.*;
import java.nio.CharBuffer;
import java.util.Arrays;

public class BCryptHashGenerator {

    public static void main(String[] args) {
        JPasswordField field = new JPasswordField(24);

        int result = JOptionPane.showConfirmDialog(
                null,
                field,
                "请输入管理员密码",
                JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE
        );

        if (result != JOptionPane.OK_OPTION) {
            return;
        }

        char[] password = field.getPassword();

        try {
            BCryptPasswordEncoder encoder =
                    new BCryptPasswordEncoder(12);

            String hash = encoder.encode(CharBuffer.wrap(password));

            System.out.println("BCrypt 哈希（成本 12）：");
            System.out.println(hash);

        } finally {
            Arrays.fill(password, '\0');
            field.setText("");
        }
    }
}
