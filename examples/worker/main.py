import flet as ft
from flet_android_background import ForegroundService

from jobs import save


async def main(page: ft.Page):
    worker = ForegroundService()
    status = ft.Text("Queue a job, close the app, then check its state.")
    storage = ft.SharedPreferences()

    async def enqueue(e):
        work_id = await worker.enqueue_work(
            save, {"text": "Saved in the background"}, delay_seconds=30,
            max_attempts=3, unique_name="save-example",
        )
        await storage.set("worker.id", work_id)
        status.value = f"Queued {work_id}"
        page.update()

    async def check(e):
        work_id = await storage.get("worker.id")
        status.value = (await worker.work_state(work_id) or "Expired") if work_id else "No job"
        page.update()

    async def cancel(e):
        work_id = await storage.get("worker.id")
        if work_id:
            await worker.cancel_work(work_id)
        await check(e)

    page.add(status, ft.Button("Queue", on_click=enqueue),
             ft.Button("Check", on_click=check), ft.Button("Cancel", on_click=cancel))


ft.run(main)
