"""Browser regressions against built-in demos. No real turns, edits or deletions."""
import os
import re
import shutil
from playwright.sync_api import sync_playwright, expect

BASE = os.getenv("CODEX_WEB_VERIFY_URL", "http://127.0.0.1:8765/").rstrip("/") + "/"


def luminance(rgb):
    channels = [int(value) / 255 for value in re.findall(r"\d+", rgb)[:3]]
    linear = [x / 12.92 if x <= 0.04045 else ((x + 0.055) / 1.055) ** 2.4 for x in channels]
    return sum(a * b for a, b in zip(linear, (0.2126, 0.7152, 0.0722)))


def check_dark_contrast(page, foreground, background):
    ink = page.locator(foreground).first.evaluate("el => getComputedStyle(el).color")
    surface = page.locator(background).first.evaluate("el => getComputedStyle(el).backgroundColor")
    assert (luminance(ink) + 0.05) / (luminance(surface) + 0.05) >= 4.5, (foreground, ink, surface)


def check_workspace(page):
    page.goto(BASE + "?demo=chat")
    toggle = page.locator(".activity-toggle")
    expect(toggle).to_have_text("Worked for 1m 9s", use_inner_text=True)
    expect(page.locator(".activity-list")).to_have_count(0)
    toggle.click()
    expect(page.locator(".activity-commentary")).to_have_count(2)
    expect(page.locator(".work-summary")).to_have_text(["Read a file, searched files", "Edited 2 files, ran a command"])
    toggle.click()
    expect(page.locator(".code-block .hljs-keyword").first).to_be_visible()
    page.get_by_role("button", name="Copy code").click()
    expect(page.locator(".code-block button")).to_have_text("Copied")
    page.get_by_role("button", name="Settings", exact=True).click()
    expect(page.get_by_text("File previews", exact=True)).to_have_count(0)
    page.get_by_role("button", name="Dark", exact=True).click()
    page.get_by_label("Close settings").click()
    expect(page.locator("html")).to_have_attribute("data-theme", "dark")
    check_dark_contrast(page, ".header-button", ".workspace-header")
    files = page.get_by_role("button", name="Files", exact=True)
    files.click()
    drawer = page.locator(".file-drawer")
    expect(drawer).to_be_visible()
    expect(page.locator(".tree-row.file").first).to_be_visible()
    check_dark_contrast(page, ".tree-row.file", ".tree-pane")
    for _ in range(15):
        page.keyboard.press("Tab")
        assert drawer.evaluate("panel => panel.contains(document.activeElement)")
    page.keyboard.press("Escape")
    expect(drawer).to_have_count(0)
    expect(files).to_be_focused()
    page.get_by_label("Select threads", exact=True).click()
    search = page.get_by_placeholder("Search threads")
    search.fill("caching")
    page.locator(".bulk-select-all").click()
    search.fill("auth")
    expect(page.get_by_label("Archive selected")).to_be_disabled()
    expect(page.get_by_label("Delete selected")).to_be_disabled()
    page.locator(".bulk-select-all").click()
    page.get_by_label("Archive selected").click()
    search.clear()
    expect(page.locator(".thread-list")).to_contain_text("Add caching layer")
    expect(page.locator(".thread-list")).not_to_contain_text("Refactor auth flow")
    composer = page.locator(".composer textarea")
    composer.fill("Test switching during a reply")
    page.locator("button.send").click()
    page.locator(".thread-main").filter(has_text="Add caching layer").click()
    expect(composer).to_be_enabled()
    page.get_by_role("button", name="Explore project").click()
    expect(composer).not_to_be_empty()
    expect(page.locator(".message.user")).to_have_count(0)


def check_quick_open(page):
    page.goto(BASE + "?demo=chat")
    trigger = page.get_by_role("button", name="Quick open", exact=True)
    trigger.click()
    search = page.get_by_role("combobox", name="Search actions, threads and files")
    expect(search).to_be_focused()
    search.press("ArrowDown")
    expect(page.locator('.quick-results [aria-selected=true]')).to_have_text("Project files")
    search.press("Escape")
    expect(trigger).to_be_focused()
    page.keyboard.press("Control+k")
    search.fill("caching")
    search.press("Enter")
    expect(page.locator(".thread-heading")).to_contain_text("Add caching layer")
    page.keyboard.press("Control+k")
    search.fill("users.ts")
    first = page.get_by_role("option", name=re.compile("users.ts"))
    expect(first).to_be_visible()
    search.press("Enter")
    edit = page.get_by_role("button", name="Edit", exact=True)
    expect(edit).to_be_visible()
    assert not page.evaluate(r"""performance.getEntriesByType("resource").some(
        r => /\/editor-.*\.js$/.test(r.name))""")
    edit.click()
    editor = page.locator(".cm-content")
    expect(editor.locator(".tok-keyword").first).to_be_visible()
    expect(editor).to_be_focused()
    editor.press("Control+End")
    page.keyboard.insert_text("// Quick save")
    status = page.locator(".edit-state")
    expect(status).to_have_text("Unsaved")
    editor.press("Control+s")
    expect(status).to_have_text("Saved")
    expect(editor).to_be_focused()
    editor.press("Control+f")
    find = page.locator('.cm-search input[name="search"]')
    expect(find).to_be_focused()
    find.press_sequentially("Quick save")
    page.locator('.cm-search input[name="replace"]').press_sequentially("Second edit")
    page.locator('.cm-search button[name="replaceAll"]').click()
    expect(editor).to_contain_text("Second edit")
    page.keyboard.press("Escape")
    expect(find).to_have_count(0)
    expect(status).to_have_text("Unsaved")
    editor.press("Control+z")
    expect(editor).to_contain_text("Quick save")
    expect(status).not_to_have_text("Unsaved")
    page.get_by_role("button", name="Close files").click()
    page.keyboard.press("Control+k")
    search.fill("users.ts")
    first.click()
    expect(page.locator(".file-lines")).to_contain_text("// Quick save")
    edit.click()
    expect(editor).to_be_focused()
    editor.press("Control+End")
    page.keyboard.insert_text(" unsaved")
    page.once("dialog", lambda dialog: dialog.dismiss())
    page.get_by_role("button", name="Cancel", exact=True).click()
    expect(editor).to_contain_text(" unsaved")
    page.once("dialog", lambda dialog: dialog.accept())
    page.get_by_role("button", name="Cancel", exact=True).click()
    expect(editor).to_have_count(0)
    expect(page.locator(".file-lines")).not_to_contain_text(" unsaved")


def check_activity_and_office(page):
    page.goto(BASE + "?demo=working")
    expect(page.locator(".work-current")).to_contain_text("npm test")
    page.locator(".activity-toggle").click()
    expect(page.locator(".work-summary")).to_have_count(3)
    expect(page.locator(".work-summary").last).to_have_text("Running a command")
    page.locator(".work-summary").last.click()
    expect(page.locator(".activity-list .tool-row.command")).to_have_count(1)
    page.wait_for_function("""() =>
        document.querySelector('.activity-group').getBoundingClientRect().bottom <=
        document.querySelector('.composer-wrap').getBoundingClientRect().top""", timeout=5000)
    page.locator(".tool-row.command .tool-summary").click()
    expect(page.locator(".tool-output")).to_contain_text("validation tests")
    page.locator(".activity-toggle").click()
    expect(page.locator(".activity-list")).to_have_count(0)
    assert not page.evaluate("""performance.getEntriesByType("resource").some(
        r => r.name.includes("office.worker") || r.name.includes("OfficePreview"))""")
    for name, selector, expected in [
        ("Brief.docx", ".word-page", "API release brief"),
        ("Plan.xlsx", ".sheet-grid", "Define schema"),
        ("Review.pptx", ".slide-view", "Release review"),
    ]:
        page.goto(BASE + "?demo=chat&file=Office%2F" + name)
        expect(page.locator(".preview-choice .file-primary")).to_have_text("Download")
        page.get_by_role("button", name="Preview", exact=True).click()
        expect(page.locator(selector)).to_contain_text(expected, timeout=12000)
        expect(page.locator(".file-bytes")).to_be_visible()
        expect(page.get_by_role("button", name="Edit", exact=True)).to_have_count(0)
        if name.endswith(".xlsx"):
            page.get_by_role("button", name="Coverage", exact=True).click()
            expect(page.locator(selector)).to_contain_text("Sessions")
        if name.endswith(".pptx"):
            page.get_by_label("Next slide").click()
            expect(page.locator(selector)).to_contain_text("Input checks")


def check_questions(page):
    page.goto(BASE + "?demo=questions")
    first = page.locator(".question-option input").first
    first.check()
    page.keyboard.press("Tab")
    answer = page.get_by_label("Your answer")
    expect(answer).to_be_focused()
    expect(first).to_be_checked()
    expect(page.get_by_role("button", name="Next")).to_be_enabled()
    answer.fill("A custom answer")
    expect(first).not_to_be_checked()
    page.set_viewport_size({"width": 390, "height": 460})
    page.wait_for_function("""() => {
        const field = document.activeElement.getBoundingClientRect();
        return field.top >= 0 && field.bottom <=
          document.querySelector(".composer-wrap").getBoundingClientRect().top;
    }""")


def main():
    with sync_playwright() as playwright:
        executable = os.getenv("CHROMIUM_PATH") or shutil.which("chromium")
        browser = playwright.chromium.launch(executable_path=executable)
        try:
            check_workspace(browser.new_page(viewport={"width": 1366, "height": 860}))
            check_quick_open(browser.new_page(viewport={"width": 1280, "height": 860}))
            check_activity_and_office(browser.new_page(viewport={"width": 390, "height": 844}))
            check_questions(browser.new_page(viewport={"width": 390, "height": 844}))
        finally:
            browser.close()
    print("Workspace and keyboard regressions passed")


if __name__ == "__main__":
    main()
