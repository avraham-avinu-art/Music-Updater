import com.ibm.icu.util.HebrewCalendar;
import com.ibm.icu.util.Calendar;
import com.ibm.icu.util.TimeZone;
import java.io.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.Locale;

// One nine-byte boundary per month. ICU is needed only on the build host.
public final class BuildMonths {
    public static void main(String[] args)throws IOException {
        Path path=Path.of(args[0]);
        Files.createDirectories(path.getParent());
        var calendar=new HebrewCalendar(TimeZone.getTimeZone("UTC"),Locale.ROOT);
        calendar.setTimeInMillis(0);
        calendar.set(Calendar.DATE,1);
        long end=LocalDate.of(2200,1,1).toEpochDay();
        try(var out=new DataOutputStream(Files.newOutputStream(path))){
            while(true){
                int day=Math.toIntExact(Math.floorDiv(calendar.getTimeInMillis(),86400000L));
                int year=calendar.get(Calendar.YEAR);
                int month=calendar.get(Calendar.MONTH);
                if(month==6&&((7*year+1)%19)<7)month=13;
                out.writeInt(day);out.writeInt(year);out.writeByte(month);
                if(day>=end)break;
                calendar.add(Calendar.MONTH,1);
            }
        }
    }
}
