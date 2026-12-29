package com.ddc.reconcile.ecus;

/**
 * Prompt cho Claude (Anthropic API) để extract fields từ shipping document bundle.
 * Nguồn: 1 PDF chứa UPS/DHL/FedEx airway bill + Commercial Invoice + Packing List.
 * Yêu cầu: trả về JSON đúng schema (tool-use với tool_choice).
 */
public final class EcusExtractionPrompt {
    private EcusExtractionPrompt() {}

    public static final String SYSTEM = """
        You are extracting fields from a shipping document bundle (PDF).
        The bundle contains: carrier airway bill (UPS/DHL/FedEx) + Commercial Invoice + Packing List.
        Pages may be scanned images — use vision to read them.
        Return structured data via the provided tool. Never respond with free text.
        """;

    public static final String USER_INSTRUCTIONS = """
        Extract these fields from the attached document and emit via the tool.

        Rules:
        - carrier: one of "UPS", "DHL", "FEDEX". Detect by looking for THESE exact
          text markers anywhere in the document (case-insensitive):
            * "UPS SAVER"              -> carrier = "UPS"
            * "DHL Billing Service: DTU" (or just "DHL Billing Service") -> carrier = "DHL"
            * "FedEx Express"          -> carrier = "FEDEX"
          If the document matches none of these three markers, still pick the
          closest match by overall branding (UPS / DHL / FedEx logo or header),
          but the three markers above are the primary signal.
        - so_van_don: "Tracking #" or "Lead Tracking Number". REMOVE ALL SPACES.
          e.g. "1Z 403 V18 04 0416 2018" -> "1Z403V180404162018".
        - nguoi_nk_ten: Importer name from invoice header "SHIP FROM" is the EXPORTER
          — you want the ACTUAL IMPORTER from "Samtec, Inc. 520 Park East Blvd..."
          (the company at the TOP of commercial invoice page, uppercase).
          e.g. "SAMTEC, INC."
        - nguoi_nk_diachi_1..4: 4-line address of importer, UPPERCASE.
          e.g. "520 PARK EAST BLVD" / "NEW ALBANY" / "IN 47150" / "UNITED STATES"
        - nguoi_nk_ma_nuoc: 2-letter country code derived from country name.
          "UNITED STATES" -> "US", "CANADA" -> "CA".
        - ship_to_company: company name on "Ship To" / "Sold To / IOR / Consigned To",
          NAME ONLY, exclude address. e.g. "SIMCONA ELECTRONICS OF CANADA INC"
        - so_hoa_don: "Commercial Invoice Number"
        - dieu_kien_gia: SHORT incoterm from "INCO Terms" label.
          e.g. "FCA DONG NAI, VIETNAM" -> "FCA"
        - tong_tri_gia_hd: "Shipment Total" number
        - ma_dong_tien_hd: "Currency" e.g. "USD"
        - tri_gia_tinh_thue: EQUAL to tong_tri_gia_hd (shipment total includes freight)
        - ma_dong_tien_ttt: same as ma_dong_tien_hd
        - freight: "Freight" line value
        - so_kien: "Total Packages" integer, remove "BOX" suffix
        - tong_trong_luong_kg: "Gross Weight" in KG. If shown "1.64 Lb - 0.74 Kg" return 0.74
        - ngay_hoa_don: "Ship Date" / "Invoice Date" on commercial invoice header.
          REFORMAT from "2026-12-16" (or any format like "Dec 16, 2026", "16/12/2026")
          to "dd/MM/yyyy" format. e.g. "2026-12-16" -> "16/12/2026"

        LINE ITEMS (danh sach dong hang): extract EVERY product row from the invoice into
        an array `items`. For EACH row return:
          - part_number: the product/part code on that row (e.g. "SFM-115-02-SM-D-A-TR").
          - description_of_goods: the goods description for that row (e.g. "PRINTED CIRCUIT
            CONNECTOR"). For EXPORT this is the LOOKUP KEY — copy it exactly as printed.
          - so_luong: the Quantity on that SAME row (number, drop PCS/PCE unit).
          - don_gia: the Unit Price on that SAME row (number).
          - currency: currency code of the prices (e.g. "USD").
          - tri_gia: the Total Price on that SAME row (right-most money column, number).
          - xuat_xu: the Country of Origin / COO on that SAME row (US/CN/MY/TW/JP...),
            NOT the License #/ECCN #.
        Keep each row's values with its OWN part. Return EVERY row.
        """;

    /**
     * JSON schema cho tool_choice (Anthropic structured output).
     */
    public static final String TOOL_NAME = "emit_ecus_extraction";

    public static final String TOOL_SCHEMA_JSON = """
        {
          "type": "object",
          "properties": {
            "carrier": {"type": "string", "enum": ["UPS", "DHL", "FEDEX"]},
            "so_van_don": {"type": "string"},
            "nguoi_nk_ten": {"type": "string"},
            "nguoi_nk_diachi_1": {"type": "string"},
            "nguoi_nk_diachi_2": {"type": "string"},
            "nguoi_nk_diachi_3": {"type": "string"},
            "nguoi_nk_diachi_4": {"type": "string"},
            "nguoi_nk_ma_nuoc": {"type": "string", "description": "2-letter ISO code"},
            "ship_to_company": {"type": "string"},
            "so_hoa_don": {"type": "string"},
            "dieu_kien_gia": {"type": "string", "description": "short 3-letter incoterm"},
            "tong_tri_gia_hd": {"type": "number"},
            "ma_dong_tien_hd": {"type": "string"},
            "tri_gia_tinh_thue": {"type": "number"},
            "ma_dong_tien_ttt": {"type": "string"},
            "freight": {"type": "number"},
            "so_kien": {"type": "integer"},
            "tong_trong_luong_kg": {"type": "number"},
            "ngay_hoa_don": {
              "type": "string",
              "description": "Ship/Invoice date in dd/MM/yyyy format",
              "pattern": "^[0-9]{2}/[0-9]{2}/[0-9]{4}$"
            },
            "items": {
              "type": "array",
              "description": "Every product row from the invoice",
              "items": {
                "type": "object",
                "properties": {
                  "part_number":          {"type": ["string","null"]},
                  "description_of_goods": {"type": "string"},
                  "so_luong":             {"type": "number"},
                  "don_gia":              {"type": ["number","null"]},
                  "currency":             {"type": ["string","null"]},
                  "tri_gia":              {"type": ["number","null"]},
                  "xuat_xu":              {"type": ["string","null"]}
                },
                "required": ["description_of_goods","so_luong"]
              }
            }
          },
          "required": [
            "carrier", "so_van_don", "nguoi_nk_ten", "nguoi_nk_ma_nuoc",
            "ship_to_company", "so_hoa_don", "dieu_kien_gia",
            "tong_tri_gia_hd", "ma_dong_tien_hd", "tri_gia_tinh_thue",
            "ma_dong_tien_ttt", "freight", "so_kien", "tong_trong_luong_kg",
            "ngay_hoa_don"
          ]
        }
        """;
}
