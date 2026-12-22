package com.ddc.reconcile.extract;

import java.math.BigDecimal;
import java.text.Normalizer.Form;

/** Chuan hoa gia tri de so khop (dung o Phase doi chieu). */
public final class Normalizer {
    private Normalizer() {}

    /** Bo dau, ve chu thuong, gom khoang trang. */
    public static String norm(String s) {
        if (s == null) return "";
        String x = java.text.Normalizer.normalize(s, Form.NFD)
                .replaceAll("\\p{M}", "")
                .replace('đ', 'd').replace('Đ', 'D');
        x = x.toLowerCase().trim().replaceAll("\\s+", " ");
        return x;
    }

    /** Chuan hoa so ve chuoi (1.234,56 -> 1234.56). Giu nguyen neu khong parse duoc. */
    public static String normNumber(String s) {
        BigDecimal b = numberValue(s);
        return b == null ? (s == null ? "" : s.trim()) : b.stripTrailingZeros().toPlainString();
    }

    /** Chi giu chu so (va dau tru dau tien neu co). */
    public static String digits(String s) {
        if (s == null) return "";
        return s.replaceAll("[^0-9]", "");
    }

    /** Ma kho/dia diem: chu HOA + chu so, bo khoang trang va ky tu khac. */
    public static String code(String s) {
        if (s == null) return "";
        return s.toUpperCase().replaceAll("[^A-Z0-9]", "");
    }

    /**
     * Parse so theo ca kieu VN (1.234,56) va quoc te (1,234.56), bo don vi (kg, PCS...).
     * 112.430 -> 112430 ; 899,44 -> 899.44 ; 654.8300 -> 654.83
     */
    /**
     * Quy doi so ve 1 chuan de so sanh (BigDecimal, bo qua so 0 thua).
     * To khai = chuan VN (dau phay = thap phan, dau cham = nghin).
     * Invoice = chuan quoc te (dau cham = thap phan, dau phay = nghin).
     * Vi du: "107,1" = "107.1000" = 107.1 ; "159,6" = "159.60000" = 159.6.
     */
    public static BigDecimal numberValue(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[^0-9.,-]", "").trim();
        boolean neg = t.startsWith("-");
        t = t.replace("-", "");
        if (t.isEmpty()) return null;
        int dots = count(t, '.'), commas = count(t, ',');
        int lastDot = t.lastIndexOf('.'), lastComma = t.lastIndexOf(',');
        if (dots > 0 && commas > 0) {
            // ca hai dau -> dau xuat hien SAU cung la thap phan
            if (lastComma > lastDot) t = t.replace(".", "").replace(",", "."); // 1.234,56 (VN)
            else t = t.replace(",", "");                                       // 1,234.56 (quoc te)
        } else if (commas > 0) {
            if (commas > 1) t = t.replace(",", "");  // 1,234,567 -> nghin
            else t = t.replace(",", ".");            // 107,1 -> 107.1 (VN thap phan)
        } else if (dots > 0) {
            if (dots > 1) t = t.replace(".", "");    // 1.234.567 -> nghin
            else if (t.substring(lastDot + 1).length() == 3) t = t.replace(".", ""); // 450.000 -> 450000
            // 1 dau cham, so chu so sau != 3 -> coi la thap phan (107.1000, 245.00)
        }
        try {
            BigDecimal b = new BigDecimal(t);
            return neg ? b.negate() : b;
        } catch (Exception e) {
            return null;
        }
    }

    private static int count(String s, char c) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) == c) n++;
        return n;
    }

    // Tat ca ma ISO 3166-1 alpha-2 (de nhan dien bat ky ma nuoc 2 ky tu, khong hardcode vai nuoc).
    private static final java.util.Set<String> ISO2 = new java.util.HashSet<>(java.util.Arrays.asList((
            "AD AE AF AG AI AL AM AO AQ AR AS AT AU AW AX AZ BA BB BD BE BF BG BH BI BJ BL BM BN BO BQ BR BS BT BV BW BY BZ " +
                    "CA CC CD CF CG CH CI CK CL CM CN CO CR CU CV CW CX CY CZ DE DJ DK DM DO DZ EC EE EG EH ER ES ET FI FJ FK FM FO FR " +
                    "GA GB GD GE GF GG GH GI GL GM GN GP GQ GR GS GT GU GW GY HK HM HN HR HT HU ID IE IL IM IN IO IQ IR IS IT JE JM JO JP " +
                    "KE KG KH KI KM KN KP KR KW KY KZ LA LB LC LI LK LR LS LT LU LV LY MA MC MD ME MF MG MH MK ML MM MN MO MP MQ MR MS MT MU MV MW MX MY MZ " +
                    "NA NC NE NF NG NI NL NO NP NR NU NZ OM PA PE PF PG PH PK PL PM PN PR PS PT PW PY QA RE RO RS RU RW " +
                    "SA SB SC SD SE SG SH SI SJ SK SL SM SN SO SR SS ST SV SX SY SZ TC TD TF TG TH TJ TK TL TM TN TO TR TT TV TW TZ " +
                    "UA UG UM US UY UZ VA VC VE VG VI VN VU WF WS YE YT ZA ZM ZW").split(" ")));

    // Ten day du (tieng Anh/Viet thuong gap) -> ma ISO2. Quet TRUOC ma 2 ky tu de tranh nham.
    private static final java.util.LinkedHashMap<String, String> COUNTRY_NAMES = new java.util.LinkedHashMap<>();
    static {
        String[][] N = {
                {"UNITED STATES","US"},{"U.S.A","US"},{"USA","US"},{"AMERICA","US"},{"HOA KY","US"},
                {"CHINA","CN"},{"CHINE","CN"},{"TRUNG QUOC","CN"},{"P.R.C","CN"},{"PRC","CN"},
                {"JAPAN","JP"},{"NHAT BAN","JP"},{"NHAT","JP"},
                {"TAIWAN","TW"},{"DAI LOAN","TW"},{"CHINESE TAIPEI","TW"},
                {"MALAYSIA","MY"},{"MA LAI","MY"},
                {"SINGAPORE","SG"},
                {"THAILAND","TH"},{"THAI LAN","TH"},
                {"SOUTH KOREA","KR"},{"KOREA","KR"},{"HAN QUOC","KR"},
                {"VIETNAM","VN"},{"VIET NAM","VN"},
                {"PHILIPPIN","PH"},
                {"INDONESIA","ID"},
                {"GERMANY","DE"},{"DEUTSCHLAND","DE"},{"DUC","DE"},
                {"MEXICO","MX"},
                {"COSTA RICA","CR"},{"RCA","CR"},
                {"UNITED KINGDOM","GB"},{"ENGLAND","GB"},{"BRITAIN","GB"},
                {"FRANCE","FR"},{"PHAP","FR"},
                {"ITALY","IT"},{"ITALIA","IT"},
                {"INDIA","IN"},{"AN DO","IN"},
                {"HONG KONG","HK"},{"HONGKONG","HK"},
                {"CANADA","CA"},{"AUSTRALIA","AU"},{"NETHERLANDS","NL"},{"HOLLAND","NL"},
                {"SWITZERLAND","CH"},{"SWEDEN","SE"},{"SPAIN","ES"},{"POLAND","PL"},
                {"CZECH","CZ"},{"AUSTRIA","AT"},{"BELGIUM","BE"},{"BRAZIL","BR"},
                {"CAMBODIA","KH"},{"CAMPUCHIA","KH"},{"LAOS","LA"},{"MYANMAR","MM"},
                {"TURKEY","TR"},{"RUSSIA","RU"},{"IRELAND","IE"},{"ISRAEL","IL"},
        };
        for (String[] p : N) COUNTRY_NAMES.put(p[0], p[1]);
    }

    private static final java.util.regex.Pattern ISO2_PATTERN = java.util.regex.Pattern.compile("[A-Z]{2}");

    /**
     * Chuan hoa nuoc xuat xu ve ma ISO2 de so sanh. Nhan dien ca ten day du va ma 2 ky tu bat ky
     * (dung tu dien ISO day du, khong chi vai nuoc). Vd "US - U.S.A." -> US, "CR - CST RCA" -> CR,
     * "made in China" -> CN, "MALAYSIA" -> MY.
     */
    public static String country(String s) {
        if (s == null) return "";
        String u = s.toUpperCase();
        // 1) Ten day du (quet truoc de tranh ma 2 ky tu ngau nhien trong ten, vd "IN" trong "CHINA")
        for (var e : COUNTRY_NAMES.entrySet()) if (u.contains(e.getKey())) return e.getValue();
        // 2) Ma ISO2 dung rieng (vd "CR", "US", token dau trong "US - U.S.A.")
        java.util.regex.Matcher m = ISO2_PATTERN.matcher(u);
        while (m.find()) if (ISO2.contains(m.group())) return m.group();
        return "";
    }

    /**
     * So tren TO KHAI = chuan Viet Nam: dau '.' = phan cach nghin, dau ',' = thap phan.
     * "112.430" -> 112430 ; "899,44" -> 899.44 ; "1.464.480.259" -> 1464480259 ; "245" -> 245
     */
    public static BigDecimal vnNumber(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[^0-9.,-]", "").trim();
        boolean neg = t.startsWith("-");
        t = t.replace("-", "");
        if (t.isEmpty()) return null;
        t = t.replace(".", "").replace(",", "."); // bo nghin, phay -> cham thap phan
        try { BigDecimal b = new BigDecimal(t); return neg ? b.negate() : b; }
        catch (Exception e) { return null; }
    }

    /**
     * So tren INVOICE/AWB/TB = chuan quoc te: dau ',' = phan cach nghin, dau '.' = thap phan.
     * "112430" -> 112430 ; "112,430" -> 112430 ; "112,430.00000" -> 112430 ; "899.44000" -> 899.44
     */
    public static BigDecimal intlNumber(String s) {
        if (s == null) return null;
        String t = s.replaceAll("[^0-9.,-]", "").trim();
        boolean neg = t.startsWith("-");
        t = t.replace("-", "");
        if (t.isEmpty()) return null;
        t = t.replace(",", ""); // bo nghin, giu cham thap phan
        try { BigDecimal b = new BigDecimal(t); return neg ? b.negate() : b; }
        catch (Exception e) { return null; }
    }

    /** Ngay -> chuoi chu so ddMMyyyy / ddMMyy. Ho tro dd/MM/yyyy, 04DEC... */
    public static String dateKey(String s) {
        if (s == null) return "";
        String d = digits(s);
        return d; // "04/12/2026" -> "04122026" ; du de so khop giua to khai & thong bao
    }

    /** So hieu chuyen bay: lay phan truoc dau '/', bo khoang trang, chu HOA. LD0561/04DEC -> LD0561 */
    public static String flightCode(String s) {
        if (s == null) return "";
        String x = s.split("/")[0];
        return code(x);
    }

    /**
     * So hoa don: bo tien to kieu "A - " o DAU (1 chu cai + gach), giu nguyen phan con lai (ca chu + so).
     * "A - VN2-20261203" -> VN220261203 ; "A - 13761873" -> 13761873 ; "VN2-20261203" -> VN220261203
     */
    public static String invoiceNo(String s) {
        if (s == null) return "";
        String t = s.trim().replaceFirst("^[A-Za-z]\\s*[-–]\\s*", ""); // bo "A - " dau
        return code(t);
    }

    /** Part number: bo khoang trang, HOA, giu chu-so-dau-cham-gach. Lay phan truoc '#'. */
    public static String partNo(String s) {
        if (s == null) return "";
        String x = s.split("#")[0];
        return x.toUpperCase().replaceAll("[^A-Z0-9]", "");
    }

    private static final String[] INCO_CODES =
            {"exw", "fca", "fas", "fob", "cfr", "cif", "cpt", "cip", "dap", "dpu", "ddp", "dat"};

    /** Chuan hoa dieu kien giao hang (Inco Terms) -> ma 3 chu (DAP...). */
    public static String incoterm(String s) {
        if (s == null) return "";
        String t = norm(s); // lowercase, bo dau
        if (t.contains("delivered at place")) return "DAP";
        if (t.contains("delivered duty paid")) return "DDP";
        if (t.contains("delivered at terminal") || t.contains("delivered at place unloaded")) return "DPU";
        if (t.contains("cost insurance and freight")) return "CIF";
        if (t.contains("cost and freight")) return "CFR";
        if (t.contains("free on board")) return "FOB";
        if (t.contains("ex works")) return "EXW";
        for (String c : INCO_CODES)
            if (t.matches(".*\\b" + c + "\\b.*")) return c.toUpperCase();
        return "";
    }
}
