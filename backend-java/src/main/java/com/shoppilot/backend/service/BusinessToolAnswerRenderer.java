package com.shoppilot.backend.service;

import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;

/**
 * 基于 Java 已提交 V003 回执结果确定性渲染自然中文回答；绝不向用户直接输出内部原始 JSON。
 */
public final class BusinessToolAnswerRenderer {
    private static final ZoneId SHOP_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter SHOP_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(SHOP_ZONE);

    private BusinessToolAnswerRenderer() { }

    public static String render(String toolName, JsonNode arguments, JsonNode result) {
        return switch (toolName) {
            case BusinessReadOnlyToolService.LIST_PRODUCTS -> renderProductList(arguments, result);
            case BusinessReadOnlyToolService.GET_PRODUCT_DETAIL -> renderProductDetail(result);
            case BusinessReadOnlyToolService.LIST_ORDERS -> renderOrderList(arguments, result);
            case BusinessReadOnlyToolService.GET_ORDER_DETAIL -> renderOrderDetail(result);
            default -> throw new IllegalArgumentException("Unsupported business tool: " + toolName);
        };
    }

    private static String renderProductList(JsonNode args, JsonNode result) {
        boolean hasData = result.get("has_data").booleanValue();
        String total = result.get("total").stringValue();
        long totalCount = Long.parseLong(total);
        int page = result.get("page").intValue();
        int size = result.get("size").intValue();
        var items = result.get("items");
        boolean filtered = args != null && (args.has("keyword") || args.has("status"));
        if (!hasData || totalCount == 0L) {
            return filtered ? "当前筛选条件下没有找到匹配的商品。" : "你的店铺目前还没有商品。";
        }
        if (items.isEmpty()) {
            return "共查询到 " + total + " 个商品，第 " + page + " 页没有更多数据，请查看更早的页码。";
        }
        long startIdx = (long) (page - 1) * size + 1;
        long endIdx = startIdx + items.size() - 1;
        var out = new StringBuilder();
        out.append("共查询到 ").append(total).append(" 个商品（第 ").append(page)
                .append(" 页，当前展示第 ").append(startIdx).append("-").append(endIdx).append(" 个）：");
        int idx = 1;
        for (JsonNode item : items) {
            out.append("\n").append(idx++).append(". ")
                    .append(item.get("name").stringValue())
                    .append("（SKU：").append(item.get("sku").stringValue())
                    .append("，价格：¥").append(item.get("price").stringValue())
                    .append(" CNY，状态：").append(productStatusLabel(item.get("status").stringValue())).append("）");
        }
        if (totalCount > (long) page * size) {
            out.append("\n还有更多商品，可继续查看第 ").append(page + 1).append(" 页或补充名称/状态筛选条件。");
        } else if (page > 1) {
            out.append("\n当前已是最后一页。");
        } else {
            out.append("\n已展示全部结果。");
        }
        return out.toString();
    }

    private static String renderProductDetail(JsonNode result) {
        if (!result.get("found").booleanValue() || result.get("product").isNull()) {
            return "未找到对应商品，请确认商品编号或 SKU 后重试。";
        }
        JsonNode p = result.get("product");
        return "商品详情如下：\n"
                + "- 名称：" + p.get("name").stringValue() + "\n"
                + "- 商品编号：" + p.get("id").stringValue() + "\n"
                + "- SKU：" + p.get("sku").stringValue() + "\n"
                + "- 价格：¥" + p.get("price").stringValue() + " CNY\n"
                + "- 销售状态：" + productStatusLabel(p.get("status").stringValue()) + "\n"
                + "- 更新时间：" + formatTime(p.get("updated_at").stringValue());
    }

    private static String renderOrderList(JsonNode args, JsonNode result) {
        boolean hasData = result.get("has_data").booleanValue();
        String total = result.get("total").stringValue();
        long totalCount = Long.parseLong(total);
        int page = result.get("page").intValue();
        int size = result.get("size").intValue();
        var items = result.get("items");
        boolean filtered = args != null && (args.has("status") || args.has("start_time"));
        if (!hasData || totalCount == 0L) {
            return filtered ? "当前筛选条件下没有查询到订单记录。" : "你的店铺目前还没有订单记录。";
        }
        if (items.isEmpty()) {
            return "共查询到 " + total + " 笔订单，第 " + page + " 页没有更多数据，请查看更早的页码。";
        }
        long startIdx = (long) (page - 1) * size + 1;
        long endIdx = startIdx + items.size() - 1;
        var out = new StringBuilder();
        out.append("共查询到 ").append(total).append(" 笔订单（第 ").append(page)
                .append(" 页，当前展示第 ").append(startIdx).append("-").append(endIdx).append(" 笔）：");
        int idx = 1;
        for (JsonNode item : items) {
            out.append("\n").append(idx++).append(". 订单号 ").append(item.get("order_no").stringValue())
                    .append(" | 状态：").append(orderStatusLabel(item.get("status").stringValue()))
                    .append(" | 订单金额：¥").append(item.get("order_amount").stringValue())
                    .append(" CNY | 实付：¥").append(item.get("paid_amount").stringValue())
                    .append(" CNY | 下单时间：").append(formatTime(item.get("ordered_at").stringValue()));
        }
        if (totalCount > (long) page * size) {
            out.append("\n还有更多订单，可继续查看第 ").append(page + 1).append(" 页或补充状态/日期筛选条件。");
        } else if (page > 1) {
            out.append("\n当前已是最后一页。");
        } else {
            out.append("\n已展示全部结果。");
        }
        return out.toString();
    }

    private static String renderOrderDetail(JsonNode result) {
        if (!result.get("found").booleanValue() || result.get("order").isNull()) {
            return "未找到对应订单，请确认订单编号或订单号后重试。";
        }
        JsonNode o = result.get("order");
        var out = new StringBuilder();
        out.append("订单详情如下：\n")
                .append("- 订单号：").append(o.get("order_no").stringValue())
                .append("（编号：").append(o.get("id").stringValue()).append("）\n")
                .append("- 状态：").append(orderStatusLabel(o.get("status").stringValue())).append("\n")
                .append("- 订单金额：¥").append(o.get("order_amount").stringValue()).append(" CNY\n")
                .append("- 实付金额：¥").append(o.get("paid_amount").stringValue()).append(" CNY\n")
                .append("- 下单时间：").append(formatTime(o.get("ordered_at").stringValue()));
        if (!o.get("paid_at").isNull()) {
            out.append("\n- 支付时间：").append(formatTime(o.get("paid_at").stringValue()));
        }
        if (!o.get("completed_at").isNull()) {
            out.append("\n- 完成时间：").append(formatTime(o.get("completed_at").stringValue()));
        }
        if (!o.get("cancelled_at").isNull()) {
            out.append("\n- 取消时间：").append(formatTime(o.get("cancelled_at").stringValue()));
        }
        var items = result.get("items");
        int itemsTotal = result.get("items_total").intValue();
        boolean truncated = result.get("items_truncated").booleanValue();
        if (items.isEmpty()) {
            out.append("\n- 商品明细：暂无明细记录");
        } else {
            out.append("\n- 商品明细（共 ").append(itemsTotal).append(" 项");
            if (truncated) out.append("，当前展示前 ").append(items.size()).append(" 项");
            out.append("）：");
            for (JsonNode line : items) {
                out.append("\n  ").append(line.get("line_no").longValue()).append(". ")
                        .append(line.get("product_name").stringValue())
                        .append(" × ").append(line.get("quantity").longValue())
                        .append("（单价 ¥").append(line.get("unit_price").stringValue())
                        .append("，小计 ¥").append(line.get("line_amount").stringValue()).append(" CNY）");
            }
        }
        var refunds = result.get("refunds");
        if (!refunds.isEmpty()) {
            out.append("\n- 退款记录（").append(refunds.size()).append(" 笔）：");
            for (JsonNode refund : refunds) {
                out.append("\n  · ").append(refund.get("refund_no").stringValue())
                        .append(" | 状态：").append(refundStatusLabel(refund.get("status").stringValue()))
                        .append(" | 金额：¥").append(refund.get("amount").stringValue()).append(" CNY");
            }
        }
        return out.toString();
    }

    private static String productStatusLabel(String status) {
        return switch (status) {
            case "ON_SALE" -> "在售";
            case "OFF_SHELF" -> "已下架";
            default -> status;
        };
    }

    private static String orderStatusLabel(String status) {
        return switch (status) {
            case "CREATED" -> "待支付";
            case "PAID" -> "已支付";
            case "COMPLETED" -> "已完成";
            case "CANCELLED" -> "已取消";
            default -> status;
        };
    }

    private static String refundStatusLabel(String status) {
        return switch (status) {
            case "PROCESSING" -> "处理中";
            case "SUCCEEDED" -> "已退款";
            case "FAILED" -> "退款失败";
            default -> status;
        };
    }

    private static String formatTime(String utcIso) {
        return SHOP_TIME.format(Instant.parse(utcIso)) + "（北京时间）";
    }
}
