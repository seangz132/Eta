package io.github.mangi.eta.ui.state

import io.github.mangi.eta.R
import io.github.mangi.eta.core.AppStrings

/** 导入只公开受控分类，文件内容与底层异常文本不进入界面。 */
internal fun characterCardImportMessage(code: String?): String? = when (code) {
    "CARD_V3_INVALID" -> AppStrings.get(R.string.character_import_error_v3_invalid, "The prioritized V3 character data in this PNG is corrupted and did not fall back to V2. Please redownload the original character card.",
    )
    "CARD_METADATA_MISSING" -> AppStrings.get(R.string.character_import_error_metadata_missing, "This PNG contains no character card data. Choose the original character card image instead of a screenshot or compressed copy.",
    )
    "CARD_INVALID_JSON" -> AppStrings.get(R.string.character_import_error_invalid_json, "Invalid character card JSON format. Check that the file is complete.",
    )
    "CARD_TOO_LARGE" -> AppStrings.get(R.string.character_import_error_too_large, "Character card exceeds the size limit. Simplify the card or choose a smaller file.",
    )
    "CARD_INVALID_UTF8" -> AppStrings.get(R.string.character_import_error_invalid_utf8, "Invalid text encoding. A UTF-8 encoded JSON file is required.",
    )
    "CARD_UNSUPPORTED_SPEC" -> AppStrings.get(R.string.character_import_error_unsupported_spec, "This character card format is not supported. Export it as a V2 or V3 character card and try again.",
    )
    "CARD_INVALID_PNG" -> AppStrings.get(R.string.character_import_error_invalid_png, "The PNG file is corrupted or incomplete. Please redownload the original character card.",
    )
    "CARD_INVALID_DATA" -> AppStrings.get(R.string.character_import_error_invalid_data, "Invalid character card fields. Check the name, text, greetings, and embedded worldbook data.",
    )
    else -> null
}
