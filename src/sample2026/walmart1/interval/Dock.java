package sample2026.walmart1.interval;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;

public class Dock {

    private String dockId;

    private TreeMap<Long, Long> bookedSlots;

    private ReentrantReadWriteLock lock = new ReentrantReadWriteLock();

    public Dock(String dockId) {
        this.dockId = dockId;
        bookedSlots = new TreeMap<>();
    }

    public String getDockId() {
        return dockId;
    }

    public boolean bookSlot(long start, long end) {
        lock.writeLock().lock();
        try {
            Map.Entry<Long, Long> previousEntry = bookedSlots.floorEntry(end);
            if (previousEntry != null && previousEntry.getValue() > start) {
                return false;
            }

            Map.Entry<Long, Long> nextEntry = bookedSlots.ceilingEntry(start);
            if (nextEntry != null && nextEntry.getKey() < end) {
                return false;
            }
            bookedSlots.put(start, end);
            return true;
        } finally {
            lock.writeLock().unlock();
        }
    }

    public boolean cancelSlot(long start, long end) {
        lock.writeLock().lock();
        try {
           return bookedSlots.remove(start, end);
        } finally {
            lock.writeLock().unlock();
        }
    }
}
