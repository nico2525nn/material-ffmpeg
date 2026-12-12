# FFmpeg の Makefile と一緒に読み込み、変数の中身を表示する補助ターゲット。
#   make -f Makefile -f print-var.mk print-OBJS-ffmpeg
print-%:
	@echo $($*)
