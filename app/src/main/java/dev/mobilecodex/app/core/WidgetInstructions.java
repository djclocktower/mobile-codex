package dev.mobilecodex.app.core;

/** Output schema only: the app owns all rendering and interactions. */
public final class WidgetInstructions {
    private WidgetInstructions(){}
    public static String forEnabled(boolean enabled){
        if(!enabled)return "";
        return "\n\n"+"""
            Only when a calculator, checklist, comparison of options or simple chart would help the user, you may output one JSON object in a mobile-widget code block. The code block is rendered once the reply is complete. HTML, JavaScript, external URLs, commands and native tool calls are not supported.
            Format:
            {"kind":"calculator","title":"Estimate","inputs":[{"id":"x","label":"Quantity","min":0,"max":100,"step":1,"value":10,"unit":" total"}],"outputs":[{"label":"Total","expr":["*",["ref","x"],500],"unit":" USD"}]}
            {"kind":"checklist","title":"Checklist","items":["First step","Second step"]}
            {"kind":"choice","title":"Compare","options":[{"label":"A","detail":"About A"},{"label":"B","detail":"About B"}]}
            {"kind":"bar","title":"Chart","rows":[{"label":"A","value":10},{"label":"B","value":20}]}
            Calculator expressions use only finite numbers, ["ref","inputId"], the binary operators + - * / min max, and the unary round abs. At most 8 inputs, 6 outputs, 20 checklist items, 12 options, 24 chart rows and 16 KiB of JSON in total. Do not imitate widgets for features that are not supported, and do not claim automatic actions or sending.
            """;
    }
}
