package com.ddc.reconcile.ecus;

/**
 * Validate mật khẩu theo rule:
 *  - Ít nhất 6 ký tự
 *  - Có ít nhất 1 ký tự viết hoa
 *  - Có ít nhất 1 ký tự viết thường
 *  - Có ít nhất 1 chữ số
 *  - Có ít nhất 1 ký tự đặc biệt
 *
 * Trả về message lỗi, null nếu hợp lệ.
 */
public final class PasswordValidator {
    private PasswordValidator() {}

    public static String validate(String pw) {
        if (pw == null || pw.length() < 6)
            return "Mật khẩu phải có ít nhất 6 ký tự";
        boolean upper = false, lower = false, digit = false, special = false;
        for (int i = 0; i < pw.length(); i++) {
            char c = pw.charAt(i);
            if (Character.isUpperCase(c)) upper = true;
            else if (Character.isLowerCase(c)) lower = true;
            else if (Character.isDigit(c)) digit = true;
            else special = true;
        }
        if (!upper) return "Mật khẩu phải có ít nhất 1 ký tự viết hoa";
        if (!lower) return "Mật khẩu phải có ít nhất 1 ký tự viết thường";
        if (!digit) return "Mật khẩu phải có ít nhất 1 chữ số";
        if (!special) return "Mật khẩu phải có ít nhất 1 ký tự đặc biệt";
        return null;
    }
}
