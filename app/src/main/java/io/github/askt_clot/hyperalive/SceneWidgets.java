package io.github.askt_clot.hyperalive;

/** Four display units, with at most one size of each widget. Zero is the empty row. */
public final class SceneWidgets {
    public static final int CAPACITY = 4;

    public enum Item {
        BATTERY(1, "电量", 1),
        STEPS(2, "步数", 1),
        WEATHER(3, "天气", 1),
        WEATHER_WIDE(4, "天气", 2),
        PICKUPS(5, "拿起次数", 1),
        PICKUPS_WIDE(6, "拿起次数", 2);

        public final int id;
        public final String label;
        public final int units;

        Item(int id, String label, int units) {
            this.id = id;
            this.label = label;
            this.units = units;
        }

        Item family() {
            return this == WEATHER_WIDE ? WEATHER : this == PICKUPS_WIDE ? PICKUPS : this;
        }
    }

    private static final Item[] ITEMS = Item.values();

    private SceneWidgets() {}

    private static Item fromId(int id) {
        return id >= 1 && id <= ITEMS.length ? ITEMS[id - 1] : null;
    }

    public static int normalize(int row) {
        int normalized = 0;
        int occupied = 0;
        int count = 0;
        int families = 0;
        for (int i = 0; i < CAPACITY; i++) {
            Item item = fromId((row >>> (i * 4)) & 0xF);
            if (item == null) continue;
            int family = 1 << item.family().id;
            if ((families & family) != 0 || occupied + item.units > CAPACITY) continue;
            normalized |= item.id << (count++ * 4);
            families |= family;
            occupied += item.units;
        }
        return normalized;
    }

    public static Item[] items(int row) {
        int normalized = normalize(row);
        int count = 0;
        for (int rest = normalized; rest != 0; rest >>>= 4) count++;
        Item[] selection = new Item[count];
        for (int i = 0; i < count; i++) selection[i] = fromId((normalized >>> (i * 4)) & 0xF);
        return selection;
    }

    public static boolean contains(int row, Item item) {
        for (Item selected : items(row)) {
            if (selected == item) return true;
        }
        return false;
    }

    public static int occupiedUnits(int row) {
        int occupied = 0;
        for (Item item : items(row)) occupied += item.units;
        return occupied;
    }

    /** Adding a different size replaces that widget in place. Returns -1 if the row would overflow. */
    public static int toggle(int row, Item tapped) {
        int updated = 0;
        int count = 0;
        int occupied = 0;
        boolean handled = false;
        for (Item selected : items(row)) {
            Item next = selected;
            if (selected.family() == tapped.family()) {
                handled = true;
                if (selected == tapped) continue;
                next = tapped;
            }
            updated |= next.id << (count++ * 4);
            occupied += next.units;
        }
        if (!handled) {
            if (occupied + tapped.units > CAPACITY) return -1;
            updated |= tapped.id << (count * 4);
            occupied += tapped.units;
        }
        return occupied <= CAPACITY ? updated : -1;
    }
}
