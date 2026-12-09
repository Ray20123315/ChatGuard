#!/usr/bin/env python3
"""Playwright tests against a real loopback WebPanel and synthetic SQLite rows."""
import os
import struct
from pathlib import Path
from urllib.parse import urlsplit
from playwright.sync_api import sync_playwright, expect

BASE=os.environ["CHATGUARD_TEST_URL"]
TOKEN=os.environ["CHATGUARD_WEB_TEST_TOKEN"]
OUT=Path("build/dashboard-preview")
OUT.mkdir(parents=True,exist_ok=True)

def fit(page):
    expected=page.viewport_size["width"]
    dims=page.evaluate("""() => ({
        inner:innerWidth, client:document.documentElement.clientWidth,
        scroll:document.documentElement.scrollWidth, body:document.body.scrollWidth,
        visible:visualViewport.width, left:visualViewport.offsetLeft, x:scrollX
    })""")
    for key in ("inner","client","visible"):
        assert abs(dims[key]-expected)<=1,("viewport inflation",expected,dims)
    assert max(dims["scroll"],dims["body"])<=expected+1,("horizontal page overflow",expected,dims)
    assert abs(dims["x"])<=1 and abs(dims["left"])<=1,("viewport panned",dims)

def capture(page,name,full=False):
    shot=page.screenshot(path=str(OUT/name),full_page=full)
    width=struct.unpack(">I",shot[16:20])[0]  # PNG IHDR; test deviceScaleFactor=1
    assert width==page.viewport_size["width"],("unexpected bitmap width",name,width,page.viewport_size)
    fit(page)

def close_detail(page):
    """A normal pointer click must work even at the bottom of a long record."""
    expect(page.locator("#detail")).to_be_visible()
    page.locator("#detail-body").evaluate("el => {el.scrollTop=el.scrollHeight}")
    fit(page)
    rect=page.locator("#detail").bounding_box()
    assert rect["x"]>=8 and rect["x"]+rect["width"]<=page.viewport_size["width"]-8,("dialog clipped",rect,page.viewport_size)
    close=page.get_by_role("button",name="關閉詳情")
    expect(close).to_be_in_viewport()
    close.click()  # Never force or synthesize: a real user must hit the button.
    expect(page.locator("#detail")).to_be_hidden()
    expect(page.locator("#detail-body")).to_be_empty()

def login(page,token=TOKEN):
    page.locator("#token").fill(token)
    page.locator("#login-button").click()
    expect(page.locator("#app")).to_be_visible(timeout=15000)
    expect(page.locator("#login")).to_be_hidden()

with sync_playwright() as p:
    browser=p.chromium.launch(headless=True,executable_path=os.environ.get("CHATGUARD_CHROMIUM_EXECUTABLE"),args=["--no-sandbox"])
    desktop=browser.new_context(viewport={"width":1440,"height":1080},device_scale_factor=1,locale="zh-TW")
    page=desktop.new_page()
    errors=[]; external=[]
    page.on("pageerror",lambda err:errors.append(str(err)))
    page.on("request",lambda req:external.append(req.url) if urlsplit(req.url).netloc not in ("",urlsplit(BASE).netloc) else None)
    page.goto(BASE,wait_until="networkidle")
    expect(page.locator("#login")).to_be_visible()
    expect(page.locator("#app")).to_be_hidden()
    expect(page).to_have_title("SentryBridge · 管理中心")
    expect(page.locator("#login .brand")).to_contain_text("原 ChatGuard")
    fit(page)
    capture(page,"01-login.png",full=True)
    page.locator("#token").fill("invalid-token")
    page.locator("#login-button").click()
    expect(page.locator("#login-status")).to_contain_text("Token 無效")
    expect(page.locator("#app")).to_be_hidden()
    login(page)
    expect(page.locator("#m-messages")).to_have_text("1,284")
    expect(page.locator("#m-blocked")).to_have_text("38")
    expect(page.locator("#m-pending")).to_have_text("6")
    expect(page.locator("#m-incidents")).to_have_text("4")
    expect(page.locator("#node-list .node-card")).to_have_count(4)
    expect(page.locator("#token")).to_have_value("")
    assert page.evaluate("localStorage.length===0 && sessionStorage.length===0 && document.cookie===''")
    assert page.evaluate("Array.from(document.querySelectorAll('progress')).reduce((n,x)=>n+x.value,0)===1284")
    fit(page)
    capture(page,"02-overview.png",full=True)
    expect(page.locator("#shift-pending")).to_have_text("6")
    expect(page.locator("#shift-open")).to_have_text("3")
    page.locator("#go-open").click()
    expect(page.locator("#incident-state")).to_have_value("OPEN")
    expect(page.locator("#incident-table tbody tr")).to_have_count(3)
    page.locator('[data-view="overview"]').click()
    page.locator("#go-history").click()
    expect(page.locator('[data-case-scope="history"]')).to_have_attribute("aria-pressed","true")
    expect(page.locator("#case-table tbody tr")).to_have_count(46)
    page.locator('[data-view="overview"]').click()
    page.locator("#go-pending").click()
    expect(page.locator("#case-table tbody tr")).to_have_count(6)
    page.locator("#case-kind").select_option("APPEAL")
    expect(page.locator("#case-table tbody tr")).to_have_count(2)
    page.locator("#case-kind").select_option("")
    page.locator("#case-search").fill("onerror")
    expect(page.locator("#case-table tbody tr")).to_have_count(1)
    page.locator("#case-table button").first.click()
    expect(page.locator("#detail")).to_be_visible()
    expect(page.locator("#detail-body")).to_contain_text("<img src=x onerror=")
    assert page.locator("#detail-body img").count()==0
    assert page.evaluate("window.__chatguardXss === undefined")
    capture(page,"04-case-detail.png")
    close_detail(page)
    page.locator("#case-search").fill("")
    page.locator('[data-case-scope="history"]').click()
    expect(page.locator("#case-table tbody tr")).to_have_count(46)
    page.locator('[data-case-scope="pending"]').click()
    capture(page,"03-cases.png",full=True)
    page.locator('[data-view="security"]').click()
    page.locator("#incident-state").select_option("CONFIRMED")
    expect(page.locator("#incident-table tbody tr")).to_have_count(1)
    page.locator("#incident-state").select_option("")
    expect(page.locator("#incident-table tbody tr")).to_have_count(4)
    capture(page,"05-security.png",full=True)
    page.locator('[data-view="network"]').click()
    expect(page.locator("#node-list .node-card")).to_have_count(4)
    def capped_old_snapshot(route):
        response=route.fetch()
        snapshot=response.json()
        snapshot["generatedAt"]-=600000
        snapshot["network"]={"readyNodes":[f"fixture-{i:03}" for i in range(128)],"truncated":True}
        route.fulfill(response=response,json=snapshot)
    page.route("**/api/dashboard",capped_old_snapshot)
    page.locator("#refresh").click()
    expect(page.locator("#network-limit")).to_contain_text("僅顯示前 128")
    expect(page.locator("#connection-text")).to_have_text("舊快照")
    expect(page.locator("#network-summary")).to_contain_text("至少 128")
    page.unroute("**/api/dashboard",capped_old_snapshot)
    page.locator("#refresh").click()
    expect(page.locator("#node-list .node-card")).to_have_count(4)
    page.locator('[data-view="api"]').click()
    expect(page.locator("#api-metrics")).to_contain_text("1,246")
    expect(page.locator("#api-details")).to_contain_text("623,000")
    page.route("**/api/dashboard",lambda route:route.fulfill(status=503,body="test error"))
    page.locator("#refresh").click()
    expect(page.locator("#data-error")).to_be_visible()
    expect(page.locator("#api-details")).to_contain_text("623,000")
    page.unroute("**/api/dashboard")
    page.locator("#refresh").click()
    expect(page.locator("#data-error")).to_be_hidden()
    page.route("**/api/dashboard",lambda route:route.fulfill(status=401,body="expired"))
    page.locator("#refresh").click()
    expect(page.locator("#login")).to_be_visible()
    expect(page.locator("#case-table")).to_be_empty()
    expect(page.locator("#api-details")).to_be_empty()
    expect(page.locator("#m-messages")).to_have_text("—")
    expect(page.locator("#shift-pending")).to_have_text("—")
    expect(page.locator("#shift-open")).to_have_text("—")
    page.unroute("**/api/dashboard")
    login(page)
    page.locator("#lock").click()
    expect(page.locator("#login")).to_be_visible()
    expect(page.locator("#recent-cases")).to_be_empty()
    expect(page.locator("#detail-body")).to_be_empty()
    assert TOKEN not in page.content()
    assert not errors,errors
    assert not external,external
    desktop.close()

    mobile=browser.new_context(viewport={"width":390,"height":844},device_scale_factor=1,is_mobile=True,has_touch=True,locale="zh-TW")
    page=mobile.new_page()
    page.goto(BASE,wait_until="networkidle")
    fit(page)
    capture(page,"06-mobile-login.png",full=True)
    login(page);fit(page)
    capture(page,"07-mobile-overview.png",full=True)
    page.locator('[data-view="cases"]').click();fit(page)
    expect(page.locator("#case-table tbody tr")).to_have_count(6)
    assert page.locator("#case-table").evaluate("el=>el.scrollWidth<=el.clientWidth+1"),"mobile case list overflow"
    capture(page,"08-mobile-cases.png",full=True)
    page.locator("#case-table button").first.click()
    expect(page.locator("#detail")).to_be_visible()
    fit(page)
    capture(page,"09-mobile-case-detail.png")
    close_detail(page)
    page.locator('[data-view="security"]').click()
    assert page.locator("#incident-table").evaluate("el=>el.scrollWidth<=el.clientWidth+1"),"mobile incident list overflow"
    page.locator("#incident-table button").first.click()
    expect(page.locator("#detail")).to_be_visible()
    close_detail(page)
    page.set_viewport_size({"width":320,"height":740})
    page.locator('[data-view="cases"]').click()
    fit(page)
    page.locator("#case-table button").first.click()
    expect(page.locator("#detail")).to_be_visible()
    close_detail(page)
    page.locator("#case-table button").first.click()
    page.keyboard.press("Escape")
    expect(page.locator("#detail")).to_be_hidden()
    expect(page.locator("#detail-body")).to_be_empty()
    mobile.close();browser.close()
print("PASS: real WebPanel browser login, triage shortcuts, filtering, reachable modal actions, XSS, stale/truncated snapshots, authorization, lock, 320px and 390px mobile")
