package app.aipages;

import android.content.Context;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@org.robolectric.annotation.Config(sdk = 28)
public class FridgeUploadTest {
    @Test public void lostWorkerReceiptUsesTheDatabaseButRejectedAccountsDoNot() throws Exception {
        String id = "39b44c8e-3a77-4b04-9cad-e6ed182ccb8a";
        class Reply extends HttpURLConnection {
            final int status;
            final ByteArrayOutputStream sent = new ByteArrayOutputStream();
            Reply(int status) throws Exception { super(new URL("https://example.invalid/updates")); this.status = status; }
            public void disconnect() {}
            public void connect() {}
            public boolean usingProxy() { return false; }
            public OutputStream getOutputStream() { return sent; }
            public int getResponseCode() { return status; }
            public InputStream getInputStream() throws IOException {
                if (status == 202) throw new SocketTimeoutException("Read timed out");
                return new ByteArrayInputStream(("{\"id\":\"" + id + "\",\"status\":\"completed\"}").getBytes(StandardCharsets.UTF_8));
            }
        }
        Reply lost = new Reply(202);
        assertFalse(FridgeUpload.workerAccepted(lost,"token",id,"2026-12-08","milk"));
        assertEquals(id,new org.json.JSONObject(lost.sent.toString("UTF-8")).getString("id"));
        assertTrue(FridgeUpload.workerAccepted(new Reply(200),"token",id,"2026-12-08","milk"));
        assertFalse(FridgeUpload.workerAccepted(new Reply(503),"token",id,"2026-12-08","milk"));
        assertThrows(IOException.class,()->FridgeUpload.workerAccepted(new Reply(403),"token",id,"2026-12-08","milk"));
    }

    @Test public void openingTheNewHouseholdLeavesLegacyRecordingsOutOfItsOutbox() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        String owner = "previous-user";
        String oldTag = "fridge-upload-" + java.util.UUID.nameUUIDFromBytes(owner.getBytes(StandardCharsets.UTF_8));
        File oldDir = new File(ctx.getFilesDir(), oldTag);
        assertTrue(oldDir.mkdirs() || oldDir.isDirectory());
        File oldJob = new File(oldDir, "1700000000000_72d06e6a-9c52-41be-85d8-28a002aeb890_2026-12-01_text");
        Files.write(oldJob.toPath(), "old inventory".getBytes(StandardCharsets.UTF_8));
        assertEquals(0, FridgeUpload.state(ctx,owner).getInt("pending"));
        assertTrue(oldJob.isFile());
    }

    @Test public void savedJobsAreOrderedAndIsolatedByUser() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        File clip = FridgeUpload.newJob(ctx,"one","ru");
        assertTrue(clip.createNewFile());
        File correction = FridgeUpload.newJob(ctx,"one","text");
        assertTrue(correction.createNewFile());
        assertTrue(clip.getName().compareTo(correction.getName()) < 0);
        assertEquals(2,FridgeUpload.state(ctx,"one").getInt("pending"));
        assertEquals(0,FridgeUpload.state(ctx,"two").getInt("pending"));
    }

    @Test public void recoverRetainsTheTranscriptUntilTheDraftIsSaved() throws Exception {
        Context ctx = RuntimeEnvironment.getApplication();
        File clip = FridgeUpload.newJob(ctx,"recover","auto");
        File blocked = new File(clip.getPath()+".blocked");
        assertTrue(blocked.createNewFile());
        Files.write(new File(clip.getPath()+".words").toPath(),"молоко".getBytes(StandardCharsets.UTF_8));
        String id = FridgeUpload.state(ctx,"recover").getString("blocked");
        assertEquals("молоко",FridgeUpload.recover(ctx,"recover",id,false));
        assertTrue(blocked.exists());
        FridgeUpload.recover(ctx,"recover",id,true);
        assertFalse(blocked.exists());
        assertThrows(IOException.class,()->FridgeUpload.recover(ctx,"recover","../other",true));
    }
}
