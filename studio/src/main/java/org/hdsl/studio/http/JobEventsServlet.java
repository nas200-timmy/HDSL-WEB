package org.hdsl.studio.http;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.hdsl.studio.job.JobEvents;

/**
 * SSE progress stream for one job, or the whole queue with ?topic=jobs
 * (docs/studio.md §6). Virtual threads make the blocking loop cheap; a comment
 * heartbeat every 15 s keeps proxies from closing the stream.
 */
public final class JobEventsServlet extends HttpServlet {

    private final JobEvents events;

    public JobEventsServlet(JobEvents events) {
        this.events = events;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse res) throws IOException {
        String topic = "jobs".equals(req.getParameter("topic"))
                ? "jobs"
                : req.getPathInfo().substring(1);
        res.setStatus(200);
        res.setContentType("text/event-stream; charset=utf-8");
        res.setHeader("Cache-Control", "no-cache");
        res.setHeader("X-Accel-Buffering", "no"); // tell reverse proxies not to buffer

        BlockingQueue<String> inbox = new LinkedBlockingQueue<>();
        try (AutoCloseable ignored = events.subscribe(topic, inbox::offer)) {
            var out = res.getWriter();
            while (true) {
                String event = inbox.poll(15, TimeUnit.SECONDS);
                if (event == null) {
                    out.write(": heartbeat\n\n"); // comment line, keeps the stream alive
                } else {
                    out.write("data: " + event.replace("\n", " ") + "\n\n");
                }
                out.flush();
                if (out.checkError()) break; // client went away
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!"client went away".equals(e.getMessage())) {
                // SSE streams end when the client disconnects; that is not an error.
                org.hdsl.studio.server.Log.info("job events stream closed: " + e);
            }
        }
    }
}
