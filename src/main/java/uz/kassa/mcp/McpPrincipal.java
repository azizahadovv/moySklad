package uz.kassa.mcp;

/** MCP so'rovi egasi: kalit kimniki (SuperAdmin) va qaysi kalit. */
public record McpPrincipal(long userId, String userName, long tokenId) {}
