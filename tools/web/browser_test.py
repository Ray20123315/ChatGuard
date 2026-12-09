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
    shot=page.screenshot(path=str(OUT/name),full_page=full,animations="disabled")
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
    mobile.close()

    # Real, independent grants are created by WebPanelTest in a temporary DB.
    # No fallback to mock credentials, routes or expected-success payloads.
    player_token=os.environ["CHATGUARD_WEB_TEST_PLAYER"]
    reviewer_token=os.environ["CHATGUARD_WEB_TEST_REVIEWER"]
    ui=browser.new_context(viewport={"width":390,"height":844},device_scale_factor=1,
                           is_mobile=True,has_touch=True,locale="zh-TW",reduced_motion="reduce")
    page=ui.new_page()
    page.on("pageerror",lambda err:errors.append(str(err)))
    page.on("request",lambda req:external.append(req.url) if urlsplit(req.url).netloc not in ("",urlsplit(BASE).netloc) else None)
    page.goto(BASE,wait_until="networkidle")
    login(page)
    expect(page.locator("#ap-review-form")).to_be_hidden()
    expect(page.locator("#ap-create-form")).to_be_hidden()
    page.locator("#open-appeal-login").click()
    expect(page.locator("#app")).to_be_hidden()
    expect(page.locator("#recent-cases")).to_be_empty()
    def grant_auth(credential,role):
        page.locator("#access-appeal").click()
        page.locator("#grant").fill(credential)
        page.locator("#grant-submit").click()
        expect(page.locator("#ap-role")).to_contain_text(role)
        expect(page.locator("#app")).to_be_hidden()
        expect(page.locator("#grant")).to_have_value("")
        fit(page)
    grant_auth(player_token,"玩家")
    expect(page.locator("#ap-review-form")).to_be_hidden()
    assert page.locator(".ap-hero").evaluate("e=>getComputedStyle(e).animationDuration==='0s'")
    ids=[]
    for seq in (1,2):
        target_id=page.locator("#ap-case option").nth(1).get_attribute("value")
        page.locator("#ap-case").select_option(target_id)
        page.locator("#ap-reason").fill("合成申訴理由 "+str(seq))
        with page.expect_response(lambda r:r.url.endswith("/api/appeals") and r.request.method=="GET"):
            page.evaluate("document.dispatchEvent(new Event('visibilitychange'))")
        expect(page.locator("#ap-reason")).to_be_focused()
        expect(page.locator("#ap-reason")).to_have_value("合成申訴理由 "+str(seq))
        page.locator("#ap-preview").click()
        expect(page.locator("#ap-confirm-copy")).to_contain_text("#"+target_id)
        page.locator("#ap-cancel").click()
        expect(page.locator("#ap-reason")).to_have_value("合成申訴理由 "+str(seq))
        page.locator("#ap-preview").click()
        page.locator("#ap-send").click()
        expect(page.locator("#ap-status")).to_contain_text("已確認收到申訴 #")
        appeal_id=page.locator("#ap-detail-title").inner_text().split("#")[1]
        assert appeal_id not in ids
        ids.append(appeal_id)
        expect(page.locator("#ap-file")).to_contain_text("合成申訴理由 "+str(seq))
        expect(page.locator("#ap-case option[value='"+target_id+"']")).to_have_count(0)
    capture(page,"10-player-appeals.png",full=True)
    page.locator("#ap-lock").click()
    expect(page.locator("#ap-records")).to_be_empty()
    expect(page.locator("#ap-file")).to_be_empty()
    expect(page.locator("#ap-reason")).to_have_value("")
    grant_auth(reviewer_token,"複核員")
    expect(page.locator("#ap-create")).to_be_hidden()
    page.set_viewport_size({"width":320,"height":740});fit(page)
    for i,decision in enumerate(("uphold","revoke")):
        row=page.locator("[data-ap-id='"+ids[i]+"']")
        row.focus();page.keyboard.press("Enter")
        expect(page.locator("#ap-detail-title")).to_be_focused()
        expect(page.locator("#ap-file")).to_contain_text("合成申訴理由 "+str(i+1))
        page.locator("#ap-verdict").select_option(decision)
        page.locator("#ap-review-note").fill("獨立複核紀錄 "+str(i+1))
        page.locator("#ap-review-form button[type=submit]").click()
        expect(page.locator("#ap-confirm-title")).to_have_text("確認裁決")
        expect(page.locator("#ap-confirm-copy")).to_contain_text("維持原判" if i==0 else "撤銷原判")
        fit(page);rect=page.locator("#ap-confirm").bounding_box()
        assert rect["x"]>=8 and rect["x"]+rect["width"]<=312,rect
        if i==0:
            capture(page,"11-review-confirm-320.png")
        page.locator("#ap-send").click()
        expect(page.locator("#ap-status")).to_contain_text("已確認裁決")
        expect(page.locator("#ap-file")).to_contain_text("獨立複核紀錄 "+str(i+1))
        expect(page.locator("#ap-review-form")).to_be_hidden()
        fit(page)
    page.locator("#ap-lock").click();grant_auth(player_token,"玩家")
    page.locator("[data-ap-filter=closed]").click()
    for i,case_id in enumerate(ids):
        page.locator("[data-ap-id='"+case_id+"']").click()
        expect(page.locator("#ap-file .status-pill")).to_have_text("維持原判" if i==0 else "已撤銷")
        expect(page.locator("#ap-file")).to_contain_text("獨立複核紀錄 "+str(i+1))
    # Server grant expiry must clear both the view and the credential from the page.
    page.route("**/api/appeals",lambda route:route.fulfill(status=401,body="expired"))
    page.locator("#ap-refresh").click()
    expect(page.locator("#appeal-app")).to_be_hidden()
    expect(page.locator("#ap-records")).to_be_empty()
    expect(page.locator("#ap-file")).to_be_empty()
    assert page.evaluate("localStorage.length===0 && sessionStorage.length===0 && document.cookie===''")
    assert all(x not in page.content() for x in (player_token,reviewer_token,TOKEN))
    assert not errors,errors
    assert not external,external
    ui.close();browser.close()
print("PASS: real WebPanel browser login, triage shortcuts, filtering, reachable modal actions, XSS, stale/truncated snapshots, authorization, lock, 320px and 390px mobile")

print("PASS: separate grants, direct player appeal, read-back receipt, cancel, independent reviewer uphold/revoke, player result, expiry, keyboard focus, 320/390px, reduced motion")
