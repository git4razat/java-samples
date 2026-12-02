package sample2026.walmart1.interval;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class WareHouseDAAS {

    private ConcurrentHashMap<String, Dock> dockMap;

    public WareHouseDAAS() {
        dockMap = new ConcurrentHashMap<>();
    }

    public void registerDock(String dockId) {
        if (dockId == null || dockId.isEmpty())
            throw new IllegalArgumentException("Invalid dockId - cannot be null or empty");

        dockMap.putIfAbsent(dockId, new Dock(dockId));
    }

    public void validateInterval(long start, long end) {
        if (start >= end)
            throw new IllegalArgumentException(
                    "Invalid interval - start cannot be after end");

    }

    public boolean bookAppointmentInDock(String dockId, long start, long end) {
        if (dockId == null || dockId.isEmpty())
                throw new IllegalArgumentException("Invalid dockId");
        validateInterval(start, end);
        Dock dock = dockMap.get(dockId);
        if (dock == null)
                throw new IllegalArgumentException("Invalid dock - " + dockId);
        return dock.bookSlot(start, end);
    }

    public String bookAppointmentInAnyDock(long start, long end) {
        validateInterval(start, end);
        for (Map.Entry<String, Dock> dockEntry : dockMap.entrySet()) {
            String dockId = dockEntry.getKey();
            Dock dock = dockEntry.getValue();
            if (dock.bookSlot(start, end)) {
                return dockId;
            }
        }
        return null;
    }

    public boolean cancelAppointment(String dockId, long start, long end) {
        if (dockId == null || dockId.isEmpty())
            throw new IllegalArgumentException("Invalid dockId");
        validateInterval(start, end);
        Dock dock = dockMap.get(dockId);
        if (dock == null)
            throw new IllegalArgumentException("Invalid dock - " + dockId);
        return dock.cancelSlot(start, end);
    }

    public static void main(String[] args) throws InterruptedException {
        WareHouseDAAS wareHouseApp = new WareHouseDAAS();
        wareHouseApp.registerDock("dock1");
        wareHouseApp.registerDock("dock2");
        wareHouseApp.registerDock("dock3");

        System.out.println("Book Appt1 - (1000, 1500) - " + wareHouseApp.bookAppointmentInDock("dock1", 1000, 1500));
        System.out.println("Book Appt2 - (1200, 1800) - " + wareHouseApp.bookAppointmentInDock("dock2", 1200, 1800));
        System.out.println("Book Appt3 - (1500, 2000) - " + wareHouseApp.bookAppointmentInDock("dock3", 1500, 2000));

        System.out.println("Book Appt4 - (1100, 1600) - dockId " + wareHouseApp.bookAppointmentInAnyDock(1100, 1600));

        AtomicInteger successes = new AtomicInteger(0);
        List<Thread> threads = new ArrayList<>();
        // 8 threads competing for the same slot [1000, 1500) on dock1
        for (int i = 0; i < 8; i++) {
            Thread t = new Thread(() -> {
                if (wareHouseApp.bookAppointmentInDock("dock1", 2000L, 3500L)) {
                    System.out.println(Thread.currentThread().getName() + " - Appointment Booked for dock1 - [2000L, 3500L)");
                    successes.incrementAndGet();
                }
            }, "thread-" + i);
            threads.add(t);
            t.start();
        }

        for (Thread t : threads) {
            t.join();
        }

        System.out.println("Successful bookings on dock1 [2000L, 3500L) (expected 1): " + successes.get());
    }



}
