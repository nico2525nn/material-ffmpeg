# Helper target loaded together with FFmpeg's Makefile to print the value of a variable.
#   make -f Makefile -f print-var.mk print-OBJS-ffmpeg
print-%:
	@echo $($*)
