package app.kitty.chat;

import androidx.annotation.NonNull;
import androidx.room.Dao;
import androidx.room.Database;
import androidx.room.Entity;
import androidx.room.Insert;
import androidx.room.Query;
import androidx.room.RoomDatabase;
import androidx.room.Transaction;

import java.util.List;

@Database(entities = ChatCacheDatabase.Part.class, version = 1, exportSchema = false)
public abstract class ChatCacheDatabase extends RoomDatabase {
    public abstract Pages pages();

    // 图片可能让单条消息超过 Android CursorWindow。分块的是整页密文，不是消息。
    @Entity(tableName = "chat_page", primaryKeys = {"owner", "position"})
    public static final class Part {
        @NonNull public final String owner;
        public final int position;
        @NonNull public final byte[] payload;

        public Part(@NonNull String owner, int position, @NonNull byte[] payload) {
            this.owner = owner;
            this.position = position;
            this.payload = payload;
        }
    }

    @Dao
    public abstract static class Pages {
        @Transaction
        @Query("SELECT * FROM chat_page WHERE owner = :owner ORDER BY position LIMIT :maxParts")
        public abstract List<Part> load(String owner, int maxParts);

        @Query("DELETE FROM chat_page WHERE owner = :owner")
        public abstract void clear(String owner);

        @Insert
        protected abstract void insert(List<Part> parts);

        @Transaction
        public void replace(String owner, List<Part> parts) {
            clear(owner);
            insert(parts);
        }
    }
}
