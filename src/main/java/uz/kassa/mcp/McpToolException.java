package uz.kassa.mcp;

/** Vosita bajarilmadi — sababi foydalanuvchiga (modelga) {@code isError:true} bilan qaytadi. */
public class McpToolException extends Exception {
    public McpToolException(String message) { super(message); }
}
