package sample2026.walmart1.trendingitems;

public class TrendingItem {
    private String itemId;

    private long frequency;

    public TrendingItem(String itemId, long frequency) {
        this.itemId = itemId;
        this.frequency = frequency;
    }

    public String getItemId() {
        return itemId;
    }

    public long getFrequency() {
        return frequency;
    }

    @Override
    public String toString() {
        return "TrendingItem{" +
                "itemId='" + itemId + '\'' +
                ", frequency=" + frequency +
                '}';
    }
}
