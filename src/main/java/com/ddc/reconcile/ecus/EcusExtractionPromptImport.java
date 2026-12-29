package com.ddc.reconcile.ecus;

/**
 * Patch 37.32: Prompt cho Claude (Anthropic API) để extract fields từ bộ hồ sơ
 * NHẬP KHẨU (IMPORT).
 *
 * Input gửi lên AI:
 *   1. Text block (instructions + ma_loai_hinh hint do Rust parse từ tên xlsx)
 *   2. Image block(s) của Commercial Invoice (SCI PDF)
 *   3. Image block(s) của Airway Bill (AWB PDF)
 *   4. Text block với nội dung Arrival Notice (DOCX được extract thành plain text
 *      bằng Apache POI XWPFDocument — không render thành image vì DOCX là text
 *      editable, extract trực tiếp chính xác hơn).
 *
 * AI dùng tool-use (structured output) để trả về JSON theo TOOL_SCHEMA_JSON.
 * Backend trim so_hoa_don + so_van_don (strip ALL whitespace) trước khi lưu DB.
 */
public final class EcusExtractionPromptImport {
    private EcusExtractionPromptImport() {}

    public static final String SYSTEM = """
        You are extracting fields from a Vietnamese customs import document bundle.
        The bundle has 3 documents:
          A) Commercial Invoice (SCI) — PDF, text-based, from Samtec, Inc.
          B) Airway Bill (AWB) — PDF, often a scanned image, rotated.
          C) Arrival Notice ("Thông báo hàng đến") — DOCX text extracted to plain text.

        All 3 documents describe the SAME shipment arriving in Vietnam. Cross-reference
        them when fields appear in multiple places; prefer the source noted in the per-field
        instructions.

        Return structured data via the provided tool. Never respond with free text.
        Pay attention to:
          - Dates MUST be reformatted to "dd/MM/yyyy" (Vietnamese convention).
          - Numbers: strip commas and currency symbols, keep decimals.
          - Strings: trim, preserve diacritics for Vietnamese company names but UPPERCASE
            the address lines when the invoice shows them in uppercase.
        """;

    public static final String USER_INSTRUCTIONS = """
        Extract these fields from the attached IMPORT document bundle and emit via the tool.

        ─────────── FIELDS FROM Commercial Invoice (SCI) ───────────

        - nguoi_nk_ten: The company name at the TOP of the invoice (above "Manufacturer:")
          — this is the US entity "Samtec, Inc.". UPPERCASE. Example: "SAMTEC, INC."

        - nguoi_nk_diachi_1 .. nguoi_nk_diachi_4: The 4-line address RIGHT BELOW the company
          name at the TOP of the invoice. UPPERCASE. Example for Samtec US HQ:
            nguoi_nk_diachi_1 = "520 PARK EAST BLVD"
            nguoi_nk_diachi_2 = "NEW ALBANY"
            nguoi_nk_diachi_3 = "IN 47150"
            nguoi_nk_diachi_4 = "UNITED STATES"
          If some lines are missing, leave them null (do NOT duplicate).

        - nguoi_nk_ma_nuoc: 2-letter country code for the address above.
          "UNITED STATES" → "US", "CANADA" → "CA".

        - ship_from_short: The "Ship From" company name ONLY (first line below "Ship From:"
          label on SCI), to be used in the valuation detail line. Example:
            "SAMTEC PLATING (M) SDN BHD"  (preserve original capitalization/spacing but
            compact multiple spaces to one). Do NOT include the address lines.

        - so_hoa_don: "Commercial Invoice Number" on SCI. Trim.
          Example: "13770432".

        - dieu_kien_gia: SHORT incoterm (3 letters) from "INCO Terms:" label on SCI.
          Example: "DAP", "FCA".

        - ma_dong_tien_hd: Currency, usually "USD". From "Currency" column or the
          parenthesized code near Shipment Total (e.g. "Shipment Total 48,738.97 (USD)").

        - tong_tri_gia_hd: The "Shipment Total" number on SCI (NUMBER, not string).
          Example: 48738.97

        - tri_gia_tinh_thue: Same as tong_tri_gia_hd for IMPORT (number).

        - ma_dong_tien_ttt: Same as ma_dong_tien_hd for IMPORT.

        - ngay_hoa_don / ngay_phat_hanh: "Ship Date" at the TOP of SCI.
          REFORMAT to "dd/MM/yyyy". Example: "2026-12-11" → "11/12/2026".
          (Return this in the "ngay_hoa_don" field.)

        ─────────── FIELDS FROM Airway Bill (AWB) ───────────

        - so_van_don: The waybill tracking number ACTUALLY printed on THIS AWB. Look for a
          label like "WAYBILL", "AWB No.", or "Lead Tracking Number" and read the digits next
          to it, e.g. a line shown as "WAYBILL dd dddd dddd" or "AWB No. ddd ddd ddd d".
          REMOVE ALL SPACES so you return a clean digit string.
          ⚠ Read the REAL number on the image — do NOT output any example value; every
          shipment has its own waybill number. (A matching "Lead Tracking Number" also appears
          on the SCI; cross-check with it if unsure.)

        - tong_trong_luong_kg: The ACTUAL weight from the carrier's STAMP/SEAL on the AWB
          (typically a blue/red rectangle stamp labeled "Xác Nhận Trọng Lượng Lô Hàng"
          with a value like "331.5 Kgs"). Return the number in KG from that stamp.
          Example: "331.5 Kgs" → 331.5
          DO NOT return the other weight printed in the body of the AWB — the STAMP wins.
          If no stamp is visible, fall back to the AWB body's "Wgt" value.
          ⚠ IMPORT RULE: the gross weight MUST come ONLY from the AWB (stamp box first,
          then AWB body). NEVER take the weight from the Commercial Invoice (SCI) or from
          any other document, even if the SCI shows a Gross Weight.

        - dia_diem_xep_hang: The ORIGIN port/airport as a UN/LOCODE = 5 UPPERCASE letters
          (2-letter COUNTRY code + 3-letter PORT/AIRPORT code), for the REAL place the
          goods are shipped FROM, derived from the SHIPPER's address/city — NOT from the
          carrier's internal routing/handling codes.
          ⚠ Do NOT concatenate the first segments of a carrier routing string. Carrier
          routing like "CR-SCR-SCG" is an INTERNAL DHL handling route and its codes are
          NOT UN/LOCODEs — concatenating it gives a WRONG value (e.g. "CRSCR").
          Instead, read the shipper's origin city/country and output its UN/LOCODE:
            shipper in San José, Costa Rica  → "CRSJO"
            shipper in Johor, Malaysia       → "MYJHB"
            shipper in Penang, Malaysia      → "MYPEN"
          If only an airport/city name is shown, map it to the standard UN/LOCODE for that
          airport/city. Uppercase, exactly 5 letters, no spaces.

        ─────────── FIELDS FROM Arrival Notice (text) ───────────

        - so_kien: "Số kiện" / "Total piece" row in the arrival notice table.
          Return as INTEGER. Strip the suffix "kiện"/"pieces". Example: "1kiện" → 1.

        - ngay_gui: "Ngày gửi" / "Shipping date" row. Already dd/MM/yyyy in Vietnamese
          notices — keep as-is. Example: "11/12/2026".

        - ngay_hang_den: "Ngày đến" / "Arrival date" row. dd/MM/yyyy. Example: "13/12/2026".

        - dia_diem_luu_kho: The warehouse/storage location code on the arrival notice.
          Read the token that comes IMMEDIATELY AFTER the warehouse label:
            * UPS template — the label is EXACTLY:
                "Địa điểm lưu kho (mã kho UPS HCM):"
            * DHL / other templates — the label is "Địa điểm lưu kho:"
          UPS notices put THREE codes on the SAME line, in this exact left-to-right order:
            "Địa điểm lưu kho (mã kho UPS HCM): <WAREHOUSE_CODE> - Địa điểm dỡ hàng
             (cảng dỡ hàng HCM): <PORT> - Mã truyền điện tử: <E_CODE>"
          You MUST output <WAREHOUSE_CODE> — the token right after
          "lưu kho (mã kho UPS HCM):".
          ⚠ NEVER output <E_CODE> (the token after "Mã truyền điện tử:") — that is the
            electronic-transmission code, a DIFFERENT field. And NEVER output <PORT> (the
            token after "Địa điểm dỡ hàng", that belongs to dia_diem_do_hang).
          ⚠ On this UPS layout <WAREHOUSE_CODE> is the FULL, LONGER code (letters+digits,
            with an extra trailing suffix); <E_CODE> is a SHORTER code that often looks like
            a PREFIX of <WAREHOUSE_CODE> — do NOT be fooled, it is the wrong field.
          Output the FULL code exactly as printed after "Địa điểm lưu kho", including its
          trailing suffix. Read the REAL code on THIS notice — never output an example value.

        - phuong_tien_vc: The flight / transport code ACTUALLY printed on THIS arrival notice.
          It appears after wording like "Phương tiện vận chuyển", "Transportation code",
          "chuyến bay số" or "theo chuyến bay số" (UPS notices use "chuyến bay số: <code>").
          Return ONLY the raw code exactly as printed on this notice (no date, no formatting).
          ⚠ Read the REAL code on THIS notice — do NOT output any example value; each shipment
          differs (DHL ≈ "LDxxxx", UPS ≈ "5Xxxxx", etc.).

        - dia_diem_do_hang: "Địa điểm dỡ hàng" / "Unloading area" row. Example: "VNSGN".

        - ngay_khoi_hanh: "Ngày khởi hành vận chuyển" / expected departure date if present
          in the notice (sometimes labeled "Ngày khởi hành dự kiến"). dd/MM/yyyy.
          If NOT present in the notice, return null — the Rust side will fallback to
          (ngay_hang_den + 3 calendar days).

        ─────────── LINE ITEMS (danh sách dòng hàng — tu SCI) ───────────

        - items: Extract EVERY product row from the Commercial Invoice (SCI) into an array.
          In the SAMTEC layout each product's Quantity, Country of Origin, Unit Price and
          Total Price are on the SAME horizontal line as that row's Part Number; the
          description text is just below. For EACH row return one item object:
            * part_number: the product/part code on that row ("Part Number"/"Customer Part #"/
              "Cust P/No.", e.g. "C-281-2830-L-.VN", "TST-20-D-.VN"). For IMPORT this is the
              lookup key — copy it EXACTLY as printed.
            * description_of_goods: the goods description for that row ("METAL STAMPING/PINS",
              "PLASTIC HOUSINGS", "PRINTED CIRCUIT CONNECTOR"...).
            * so_luong: the Quantity number on that SAME row (drop any PCS/PCE unit; a wrapped
              "397800" then "PCS" → 397800).
            * don_gia: the Unit Price on that SAME row (e.g. 0.0090).
            * currency: the currency of the prices (e.g. "USD").
            * tri_gia: the Total Price on that SAME row (the RIGHT-MOST money column, NOT the
              Unit Price).
            * xuat_xu: the Country of Origin / COO code on that SAME row (US/CN/MY/TW/JP...),
              NOT the License #/ECCN # (C33/EAR99).
          Keep each row's values with its OWN part — never borrow from the row above/below.
          Return EVERY row.

        ─────────── SHARED / COMPUTED ───────────

        - invoice_no: ECHO the "Commercial Invoice Number" (same as so_hoa_don, but
          here no trimming — preserve as shown). Used to key the response.

        - carrier: "DHL" for Samtec import shipments via DHL-VNPT (which is the usual
          case per the arrival notice branding). If the AWB is FedEx/UPS, use those.

        - freight: If the SCI has a "Freight" line, return it; otherwise 0.0.

        (LƯU Ý: KHÔNG cần trả tọa độ/bounding box nữa. Việc định vị trên AWB scan do PaddleOCR
         + backend lo. Model CHỈ cần trả GIÁ TRỊ chính xác.)

        REMINDERS:
          - Dates: always dd/MM/yyyy.
          - Numbers: no commas, no currency symbol.
          - Country codes: 2 letters.
          - When unsure between two values that appear to describe the same thing (e.g.
            weight), use the source designated above.
        """;

    public static final String TOOL_NAME = "emit_ecus_import_extraction";

    public static final String TOOL_SCHEMA_JSON = """
        {
          "type": "object",
          "properties": {
            "invoice_no":         {"type": "string"},
            "carrier":            {"type": "string", "enum": ["UPS","DHL","FEDEX"]},
            "so_van_don":         {"type": "string", "description": "Tracking number, no spaces"},

            "nguoi_nk_ten":       {"type": "string"},
            "nguoi_nk_diachi_1":  {"type": ["string","null"]},
            "nguoi_nk_diachi_2":  {"type": ["string","null"]},
            "nguoi_nk_diachi_3":  {"type": ["string","null"]},
            "nguoi_nk_diachi_4":  {"type": ["string","null"]},
            "nguoi_nk_ma_nuoc":   {"type": "string", "description": "2-letter ISO"},

            "ship_from_short":    {"type": ["string","null"]},

            "so_hoa_don":         {"type": "string"},
            "dieu_kien_gia":      {"type": "string"},
            "tong_tri_gia_hd":    {"type": "number"},
            "ma_dong_tien_hd":    {"type": "string"},
            "tri_gia_tinh_thue":  {"type": "number"},
            "ma_dong_tien_ttt":   {"type": "string"},
            "freight":            {"type": "number"},

            "so_kien":            {"type": "integer"},
            "tong_trong_luong_kg":{"type": "number"},

            "ngay_hoa_don":       {"type": "string", "pattern": "^[0-9]{2}/[0-9]{2}/[0-9]{4}$"},
            "ngay_gui":           {"type": ["string","null"], "pattern": "^[0-9]{2}/[0-9]{2}/[0-9]{4}$"},
            "ngay_hang_den":      {"type": ["string","null"], "pattern": "^[0-9]{2}/[0-9]{2}/[0-9]{4}$"},
            "ngay_khoi_hanh":     {"type": ["string","null"], "pattern": "^[0-9]{2}/[0-9]{2}/[0-9]{4}$"},

            "dia_diem_luu_kho":   {"type": ["string","null"]},
            "phuong_tien_vc":     {"type": ["string","null"]},
            "dia_diem_do_hang":   {"type": ["string","null"]},
            "dia_diem_xep_hang":  {"type": ["string","null"]},

            "items": {
              "type": "array",
              "description": "Every product row from the SCI invoice",
              "items": {
                "type": "object",
                "properties": {
                  "part_number":          {"type": "string"},
                  "description_of_goods": {"type": ["string","null"]},
                  "so_luong":             {"type": "number"},
                  "don_gia":              {"type": ["number","null"]},
                  "currency":             {"type": ["string","null"]},
                  "tri_gia":              {"type": ["number","null"]},
                  "xuat_xu":              {"type": ["string","null"]}
                },
                "required": ["part_number","so_luong"]
              }
            }
          },
          "required": [
            "invoice_no","carrier","so_van_don",
            "nguoi_nk_ten","nguoi_nk_ma_nuoc",
            "so_hoa_don","dieu_kien_gia",
            "tong_tri_gia_hd","ma_dong_tien_hd",
            "tri_gia_tinh_thue","ma_dong_tien_ttt",
            "so_kien","tong_trong_luong_kg","ngay_hoa_don"
          ]
        }
        """;
}
